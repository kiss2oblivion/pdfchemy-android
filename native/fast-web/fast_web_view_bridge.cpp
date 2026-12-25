#include <jni.h>
#include <qpdf/Pipeline.hh>
#include <qpdf/QPDF.hh>
#include <qpdf/QPDFWriter.hh>
#include <algorithm>
#include <cstdio>
#include <memory>
#include <stdexcept>
#include <unistd.h>

namespace {

using File = std::unique_ptr<FILE, decltype(&fclose)>;

File open_pdf(int descriptor)
{
    int copy = dup(descriptor);
    if (copy < 0) {
        throw std::runtime_error("Unable to duplicate PDF input");
    }
    FILE* file = fdopen(copy, "rb");
    if (file == nullptr) {
        close(copy);
        throw std::runtime_error("Unable to open PDF input");
    }
    return File(file, fclose);
}

void parse_pdf(QPDF& document, FILE* input)
{
    document.setAttemptRecovery(false);
    document.setSuppressWarnings(true);
    document.processFile("PDF", input, false);
}

class OutputPipeline : public Pipeline
{
  public:
    OutputPipeline(JNIEnv* environment, jobject output) :
        Pipeline("bounded Android output", nullptr), env(environment), stream(output)
    {
        jclass type = env->GetObjectClass(stream);
        if (type == nullptr) {
            throw std::runtime_error("Unable to obtain bounded output");
        }
        write_bytes = env->GetMethodID(type, "write", "([BII)V");
        env->DeleteLocalRef(type);
        if (write_bytes == nullptr) {
            throw std::runtime_error("Unable to obtain bounded output writer");
        }
        buffer = env->NewByteArray(chunk_size);
        if (buffer == nullptr) {
            throw std::runtime_error("Unable to allocate output buffer");
        }
    }

    ~OutputPipeline() override
    {
        env->DeleteLocalRef(buffer);
    }

    void write(unsigned char const* data, size_t size) override
    {
        while (size > 0) {
            auto length = static_cast<jsize>(std::min(size, static_cast<size_t>(chunk_size)));
            env->SetByteArrayRegion(buffer, 0, length, reinterpret_cast<const jbyte*>(data));
            if (!env->ExceptionCheck()) {
                env->CallVoidMethod(stream, write_bytes, buffer, 0, length);
            }
            if (env->ExceptionCheck()) {
                throw std::runtime_error("The bounded PDF output rejected data");
            }
            data += length;
            size -= static_cast<size_t>(length);
        }
    }

    void finish() override {}

  private:
    static constexpr jsize chunk_size = 64 * 1024;
    JNIEnv* env;
    jobject stream;
    jmethodID write_bytes = nullptr;
    jbyteArray buffer = nullptr;
};

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_pdfchemy_app_jail_engines_FastWebNative_verify(
    JNIEnv*, jobject, jint source, jint expected_pages)
{
    try {
        auto input = open_pdf(source);
        QPDF document;
        parse_pdf(document, input.get());
        return document.getAllPages().size() == static_cast<size_t>(expected_pages) &&
            document.isLinearized() && document.checkLinearization() && !document.anyWarnings();
    } catch (...) {
        return JNI_FALSE;
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_pdfchemy_app_jail_engines_FastWebNative_writeLinearized(
    JNIEnv* env, jobject, jint source, jobject target, jint page_limit)
{
    try {
        auto input = open_pdf(source);
        QPDF document;
        parse_pdf(document, input.get());
        if (document.isEncrypted()) {
            return -2;
        }
        auto pages = document.getAllPages().size();
        if (pages == 0 || pages > static_cast<size_t>(page_limit) || document.anyWarnings()) {
            return -1;
        }
        OutputPipeline output(env, target);
        QPDFWriter writer(document);
        writer.setOutputPipeline(&output);
        writer.setDecodeLevel(qpdf_dl_none);
        writer.setCompressStreams(false);
        writer.setLinearization(true);
        writer.write();
        return document.anyWarnings() ? -1 : static_cast<jint>(pages);
    } catch (...) {
        return -1;
    }
}
