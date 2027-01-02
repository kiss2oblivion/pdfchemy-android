package com.pdfchemy.app.logic

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.pdfchemy.app.jail.HostOutputTransaction
import com.pdfchemy.app.jail.IPdfJailService
import com.pdfchemy.app.jail.IPdfJailStringCallback
import com.pdfchemy.app.jail.OcrOptions
import com.pdfchemy.app.jail.WorkerResponseValidator
import com.pdfchemy.app.security.SecurityLimits
import com.pdfchemy.app.utils.DocumentStager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

object PdfGateway {
    class WorkerAdmissionBusyException(message: String = "Jail 429: BUSY") : IllegalStateException(message)
    class WorkerDiedException(message: String) : IllegalStateException(message)
    class WorkerBindingException(message: String) : IllegalStateException(message)
    class WorkerTimeoutException(message: String) : IllegalStateException(message)
    class WorkerFailure(val errorCode: Int, message: String) : IllegalStateException(message)

    /** Convert only this boundary's own timeout; caller and nested cancellation keep their identity. */
    internal suspend fun <T : Any> awaitWorkerDeadline(
        timeoutMillis: Long,
        message: String,
        block: suspend () -> T
    ): T = withTimeoutOrNull(timeoutMillis) { block() } ?: throw WorkerTimeoutException(message)

    private suspend fun request(
        context: Context,
        operation: String,
        sources: List<Uri>,
        targets: List<Uri>,
        paramsJson: String,
        invoke: (IPdfJailService, Long, List<com.pdfchemy.app.jail.StagedPdf>, List<ParcelFileDescriptor>, List<ParcelFileDescriptor>, IBinder?, IBinder, IPdfJailStringCallback) -> Unit
    ): OperationContract = withContext(Dispatchers.IO) {
        SecurityLimits.enforceStringLength(paramsJson, SecurityLimits.MAX_PARAMS_JSON_BYTES, "Request")
        SecurityLimits.requireBatchDescriptorCounts(sources.size, targets.size)
        com.pdfchemy.app.security.SourcePreservationPolicy.requireSeparateDestinations(context, sources, targets)
        val staged = mutableListOf<com.pdfchemy.app.jail.StagedPdf>()
        val inputLeases = mutableListOf<java.io.Closeable>()
        val descriptors = mutableListOf<ParcelFileDescriptor>()
        val connections = mutableListOf<ServiceConnection>()
        var jail: IPdfJailService? = null
        var operationToken: Long = 0L
        var rendererAccess: com.pdfchemy.app.sandbox.NativeRendererAccess.Permit? = null
        val scratch = com.pdfchemy.app.jail.OperationScratchBroker(context)
        val outputTransaction = try { HostOutputTransaction(context, targets, scratch.storage) }
        catch (error: Throwable) {
            runCatching { scratch.close() }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
        try {
            sources.forEach {
                val stagedLease = DocumentStager.stageDocumentCancellableWithLease(context, it)
                staged.add(stagedLease.document)
                inputLeases.add(stagedLease.lease)
            }
            require(staged.sumOf { it.size } <= SecurityLimits.MAX_BATCH_INPUT_BYTES)
            val inputs = staged.map {
                (context.contentResolver.openFileDescriptor(it.uri, "r")
                    ?: throw java.io.FileNotFoundException("Cannot open descriptor for staged document: ${it.uri}"))
                    .also(descriptors::add)
            }
            val outputs = outputTransaction.workerDescriptors

            suspend fun bind(className: String): IBinder {
                val channel = Channel<IBinder>(1)
                val connection = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                        if (service != null) channel.trySend(service)
                    }
                    override fun onServiceDisconnected(name: ComponentName?) {
                        channel.close(WorkerDiedException("Isolated worker disconnected: ${name?.className ?: className}"))
                    }
                    override fun onNullBinding(name: ComponentName?) {
                        channel.close(WorkerBindingException("Null worker binding: ${name?.className ?: className}"))
                    }
                    override fun onBindingDied(name: ComponentName?) {
                        channel.close(WorkerDiedException("Worker binding died: ${name?.className ?: className}"))
                    }
                }
                if (!context.bindService(Intent().setClassName(context, className), connection, Context.BIND_AUTO_CREATE)) {
                    throw WorkerBindingException("Failed to bind worker service: $className")
                }
                connections.add(connection)
                return awaitWorkerDeadline(30_000L, "Service binding timed out after 30s: $className") { channel.receive() }
            }

            val comicExport = operation == "COMIC_BOOK" &&
                org.json.JSONObject(paramsJson).optString("action", "pdf2cbz") == "pdf2cbz"
            var rendererConnection: ServiceConnection? = null
            val renderer = if (operation == "REDACT" || operation == "OFFICE_PPT" || comicExport) {
                rendererAccess = com.pdfchemy.app.sandbox.NativeRendererAccess.acquire()
                bind("com.pdfchemy.app.sandbox.PdfNativeRendererService").also {
                    rendererConnection = connections.lastOrNull()
                }
            } else {
                null
            }
            val binder = bind("com.pdfchemy.app.jail.PdfJailService")
            jail = IPdfJailService.Stub.asInterface(binder)

            // Synchronous admission handshake: obtain exclusive token or detect BUSY
            operationToken = jail.beginOperation(scratch)
            if (operationToken == 0L) {
                throw WorkerAdmissionBusyException("Jail 429: BUSY")
            }
            WorkerResponseValidator.validateOperation(operation)

            val response = CompletableDeferred<String>()
            val death = IBinder.DeathRecipient {
                response.completeExceptionally(WorkerDiedException("Isolated worker died"))
            }
            binder.linkToDeath(death, 0)
            val callback = object : IPdfJailStringCallback.Stub() {
                override fun onSuccess(resultJson: String) { response.complete(resultJson) }
                override fun onFailure(errorCode: Int, errorMessage: String) {
                    val ex = if (operation == "OCR_PROCESS" && errorCode == OcrPageFailure.CODE) {
                        try {
                            OcrPageFailure.validated(errorMessage, OcrOptions.fromJson(paramsJson))
                        } catch (_: Exception) {
                            WorkerFailure(400, "Invalid OCR failure report")
                        }
                    } else if (errorCode == 429 || errorMessage.contains("BUSY")) {
                        WorkerAdmissionBusyException("Jail $errorCode: $errorMessage")
                    } else {
                        WorkerFailure(errorCode, "Jail $errorCode: $errorMessage")
                    }
                    response.completeExceptionally(ex)
                }
            }

            val rawResult = try {
                awaitWorkerDeadline(
                    SecurityLimits.WORKER_DEADLINE_MS + 5000,
                    "Worker response timed out after ${SecurityLimits.WORKER_DEADLINE_MS + 5000}ms: $operation"
                ) {
                    try { invoke(jail!!, operationToken, staged, inputs, outputs, renderer, scratch, callback) }
                    finally { outputTransaction.releaseWorkerDescriptors() }
                    response.await()
                }
            } finally { runCatching { binder.unlinkToDeath(death, 0) } }

            // Worker rendering is finished; unbind renderer before releasing its access permit.
            rendererConnection?.let { conn ->
                connections.remove(conn)
                runCatching { context.unbindService(conn) }
            }
            rendererAccess?.close()
            rendererAccess = null

            scratch.verifyBudget()

            // Acceptance handshake:
            // For output operations: validate and snapshot into private FDs, validate typed response, then ACK before committing to SAF.
            if (targets.isNotEmpty()) {
                outputTransaction.validateAndSnapshot(rawResult, operation)
                val contract = WorkerResponseValidator.validate(operation, rawResult, targets.size)
                if (contract is OcrOutputContract) contract.verifySelection(OcrOptions.fromJson(paramsJson))
                check(jail.completeOperation(operationToken)) { "Worker rejected Host acceptance handshake" }
                operationToken = 0L // Successfully completed/released
                outputTransaction.commit()
                contract
            } else {
                // Non-output operation: Host validates typed response before accepting result
                val contract = WorkerResponseValidator.validate(operation, rawResult, targets.size)
                check(jail.completeOperation(operationToken)) { "Worker rejected Host acceptance handshake" }
                operationToken = 0L // Successfully completed/released
                contract
            }
        } catch (error: Throwable) {
            // Terminate worker ONLY if this operation holds a valid, active token.
            // Never abort if token == 0L (e.g. BUSY or pre-admission failure).
            if (operationToken > 0L) {
                runCatching {
                    jail?.takeIf { it.asBinder().isBinderAlive }?.abortOperation(operationToken)
                }
            }
            throw error
        } finally {
            connections.forEach { runCatching { context.unbindService(it) } }
            rendererAccess?.close()
            outputTransaction.close()
            scratch.close()
            descriptors.forEach { runCatching { it.close() } }
            staged.zip(sources).filter { (snapshot, original) -> snapshot.uri != original }.forEach { DocumentStager.release(it.first) }
            inputLeases.forEach { it.close() }
        }
    }

    suspend fun analyzePdf(context: Context, sourceUri: Uri): PdfAnalysisContract =
        request(context, "ANALYZE_PDF", listOf(sourceUri), emptyList(), "{}") { jail, token, staged, inputs, _, _, scratch, callback ->
            jail.analyzePdf(token, inputs[0], staged[0].sha256, staged[0].size, scratch, callback)
        } as PdfAnalysisContract

    suspend fun executeEngine(context: Context, engineName: String, sourceUri: Uri?, destUri: Uri?, paramsJson: String): OperationContract =
        request(context, engineName, listOfNotNull(sourceUri), listOfNotNull(destUri), paramsJson) { jail, token, staged, inputs, outputs, renderer, scratch, callback ->
            jail.executeEngine(token, engineName, inputs.firstOrNull(), outputs.firstOrNull(), paramsJson, renderer, staged.firstOrNull()?.sha256 ?: "", staged.firstOrNull()?.size ?: 0L, scratch, callback)
        }

    suspend fun executeOcr(
        context: Context, sourceUri: Uri, destUri: Uri,
        language: OcrLanguage, onProgress: (OcrProgress) -> Unit
    ): OcrOutputContract = executeOcr(
        context, sourceUri, destUri, OcrOptions(language = language.model), onProgress
    )

    suspend fun executeOcr(
        context: Context, sourceUri: Uri, destUri: Uri,
        options: OcrOptions = OcrOptions(language = OcrLanguagePreference.get(context).model),
        onProgress: (OcrProgress) -> Unit
    ): OcrOutputContract {
        var tracker: OcrProgressTracker? = null
        try {
            return request(context, "OCR_PROCESS", listOf(sourceUri), listOf(destUri), options.toJson()) {
                jail, token, staged, inputs, outputs, _, scratch, terminal ->
                val current = OcrProgressTracker(token, SecurityLimits.MAX_OUTPUT_FILES)
                tracker = current
                val progress = object : com.pdfchemy.app.jail.IPdfOcrProgressCallback.Stub() {
                    override fun onProgress(operationId: Long, completedPages: Int, totalPages: Int, saving: Boolean) {
                        try { current.accept(operationId, completedPages, totalPages, saving)?.let(onProgress) }
                        catch (_: Exception) {
                            current.close()
                            terminal.onFailure(400, "Invalid OCR progress")
                        }
                    }
                }
                val result = object : IPdfJailStringCallback.Stub() {
                    override fun onSuccess(resultJson: String) { current.close(); terminal.onSuccess(resultJson) }
                    override fun onFailure(errorCode: Int, errorMessage: String) {
                        current.close(); terminal.onFailure(errorCode, errorMessage)
                    }
                }
                jail.executeOcr(token, inputs.single(), outputs.single(), options.toJson(), staged.single().sha256,
                    staged.single().size, scratch, progress, result)
            } as OcrOutputContract
        } finally { tracker?.close() }
    }

    suspend inline fun <reified T : OperationContract> executeEngineTyped(context: Context, engineName: String, sourceUri: Uri?, destUri: Uri?, paramsJson: String): T =
        executeEngine(context, engineName, sourceUri, destUri, paramsJson) as T

    suspend fun executeEngineExtra(context: Context, engineName: String, sourceUri: Uri?, destUri: Uri?, extraUri: Uri?, paramsJson: String): OperationContract =
        request(context, engineName, listOfNotNull(sourceUri, extraUri), listOfNotNull(destUri), paramsJson) { jail, token, staged, inputs, outputs, renderer, scratch, callback ->
            jail.executeEngineExtra(token, engineName, inputs.firstOrNull(), outputs.firstOrNull(), inputs.getOrNull(1), paramsJson, renderer, staged.firstOrNull()?.sha256 ?: "", staged.firstOrNull()?.size ?: 0L, staged.getOrNull(1)?.sha256 ?: "", staged.getOrNull(1)?.size ?: 0L, scratch, callback)
        }

    suspend inline fun <reified T : OperationContract> executeEngineExtraTyped(context: Context, engineName: String, sourceUri: Uri?, destUri: Uri?, extraUri: Uri?, paramsJson: String): T =
        executeEngineExtra(context, engineName, sourceUri, destUri, extraUri, paramsJson) as T

    suspend fun executeEngineBatch(context: Context, engineName: String, sourceUris: List<Uri>, destUris: List<Uri>, paramsJson: String): OperationContract {
        // Reject before staging, scratch/collector allocation, provider access or service binding.
        SecurityLimits.requireBatchRequest(sourceUris.size, destUris.size, paramsJson)
        return request(context, engineName, sourceUris, destUris, paramsJson) { jail, token, staged, inputs, outputs, renderer, scratch, callback ->
            jail.executeEngineBatch(token, engineName, inputs.toTypedArray(), outputs.toTypedArray(), paramsJson, renderer, staged.map { it.sha256 }.toTypedArray(), staged.map { it.size }.toLongArray(), scratch, callback)
        }
    }

    suspend inline fun <reified T : OperationContract> executeEngineBatchTyped(context: Context, engineName: String, sourceUris: List<Uri>, destUris: List<Uri>, paramsJson: String): T =
        executeEngineBatch(context, engineName, sourceUris, destUris, paramsJson) as T
}
