package com.pdfchemy.app.jail

import com.pdfchemy.app.logic.ReaderInspectionContract
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ReaderInspectionTest {
    private fun clean() = JSONObject("""
        {"mode":"inline","audit":{"threatsFound":0,"isClean":true,"isEncrypted":false,"parseFailed":false,
          "jsCount":0,"launchActionsCount":0,"otherActionsCount":0,"untrustedUriCount":0,"uriCount":0,
          "attachmentCount":0,"hasMetadata":false},
          "navigation":{"sections":[],"bookmarks":[{"title":"Top","pageNumber":1,
            "children":[{"title":"Middle","pageNumber":2,"children":[{"title":"Leaf","pageNumber":3},
            {"title":"Nested","pageNumber":3,"extraDepth":1}]}]}],
            "isScannedOnly":false,"totalPages":3,"pageLabels":{"2":"iii"}}}
    """.trimIndent())

    private fun parse(obj: JSONObject, targets: Int = 0) =
        WorkerResponseValidator.validate("READER_INSPECT", obj.toString(), targets) as ReaderInspectionContract

    private fun reject(change: (JSONObject) -> Unit) {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { parse(clean().also(change)) }
    }

    @Test fun boundedTreeAndLargeOutlineDeferral() {
        val inline = requireNotNull(parse(clean()).navigation)
        assertEquals(3, inline.totalPages)
        assertEquals("iii", inline.pageLabels[2])
        assertEquals("Nested", inline.bookmarks.single().children.single().children.single().children.single().title)
        val deferred = clean().put("mode", "deferred").apply { remove("navigation") }
        val result = parse(deferred)
        assertTrue(result.audit.isClean)
        assertNull(result.navigation)
        reject { it.put("mode", "deferred") }
        reject { it.remove("navigation") }
        reject { it.put("mode", "blocked") }
        reject { it.put("extra", "x".repeat(ReaderInspectionContract.MAX_INLINE_CHARS)) }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { parse(clean(), 1) }
    }

    @Test fun onlyConsistentCleanAuditsMayCarryNavigation() {
        for (type in listOf("parseFailed", "isEncrypted", "jsCount", "launchActionsCount",
            "otherActionsCount", "untrustedUriCount")) {
            val obj = clean()
            val audit = obj.getJSONObject("audit")
            if (type.endsWith("Count")) audit.put(type, 1) else audit.put(type, true)
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { parse(obj) }
            audit.put("isClean", false).put("threatsFound", 1)
            obj.put("mode", "blocked")
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { parse(obj) }
            obj.remove("navigation")
            assertFalse(parse(obj).audit.isClean)
            obj.put("mode", "deferred")
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { parse(obj) }
        }
        reject { it.getJSONObject("audit").remove("jsCount") }
        reject { it.getJSONObject("audit").put("otherActionsCount", Int.MAX_VALUE).put("jsCount", 1) }
    }

    @Test fun rejectUnverifiedNavigationAndUnexpectedContent() {
        reject { it.getJSONObject("navigation").put("totalPages", 0) }
        reject { it.getJSONObject("navigation").put("isScannedOnly", true) }
        reject { it.getJSONObject("navigation").put("sections", JSONArray().put(JSONObject())) }
        reject { it.getJSONObject("navigation").getJSONObject("pageLabels").put("3", "iv") }
        reject { it.getJSONObject("navigation").getJSONArray("bookmarks").getJSONObject(0).put("pageNumber", 0) }
        reject { it.getJSONObject("navigation").getJSONArray("bookmarks").getJSONObject(0)
            .getJSONArray("children").getJSONObject(0).put("pageNumber", 4) }
    }
}
