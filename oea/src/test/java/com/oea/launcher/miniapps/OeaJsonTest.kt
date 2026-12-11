package com.oea.launcher.miniapps

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The JSON reader the subtitle search depends on.
 *
 * `org.json` is Android's and returns null under this project's JVM tests, so the
 * code that reads an API's answer would be untested if it used it. This is a
 * small reader of its own, and this is the file that proves it reads what an API
 * actually sends — including the reply shaped exactly like OpenSubtitles' own.
 */
class OeaJsonTest {

    @Test fun aReplyWithEveryShapeInItIsRead() {
        val text = """
            {
              "total_count": 2,
              "data": [
                {
                  "id": "1234",
                  "attributes": {
                    "language": "fr",
                    "download_count": 12480,
                    "ratings": 7.5,
                    "hearing_impaired": true,
                    "machine_translated": false,
                    "release": "The.Matrix.1999.1080p.BluRay.x264-GROUP",
                    "files": [ { "file_id": 99, "file_name": "The.Matrix.1999.fr.srt" } ],
                    "uploader": { "name": "someone" }
                  }
                },
                { "id": "5678", "attributes": { "language": "en", "files": [] } }
              ]
            }
        """.trimIndent()
        val root = OeaJson.objectOf(text)!!
        assertEquals(2, OeaJson.int(root["total_count"]))
        val data = OeaJson.list(root["data"])
        assertEquals(2, data.size)
        val first = OeaJson.obj(data.first())
        assertEquals("1234", OeaJson.string(first["id"]))
        val attributes = OeaJson.obj(first["attributes"])
        assertEquals("fr", OeaJson.string(attributes["language"]))
        assertEquals(12480, OeaJson.int(attributes["download_count"]))
        assertEquals(7.5, OeaJson.double(attributes["ratings"]) ?: 0.0, 0.0001)
        assertEquals(true, OeaJson.bool(attributes["hearing_impaired"]))
        assertEquals(false, OeaJson.bool(attributes["machine_translated"]))
        assertEquals("someone", OeaJson.string(OeaJson.obj(attributes["uploader"])["name"]))
        val file = OeaJson.obj(OeaJson.list(attributes["files"]).first())
        assertEquals("The.Matrix.1999.fr.srt", OeaJson.string(file["file_name"]))
        // An empty list is a list, not a failure.
        assertEquals(0, OeaJson.list(OeaJson.obj(OeaJson.obj(data[1])["attributes"])["files"]).size)
    }

    @Test fun escapesAndUnicodeSurviveTheRoundTrip() {
        // Written as a raw string so the JSON escapes are the JSON's own, not
        // Kotlin's: a French title with a quote in it is not unusual, and a reader
        // that drops the escape turns the search into a different one.
        val text = """{"title":"L'\u00e9t\u00e9 \\"quoted\\" \\u00e9t\u00e9","nbsp":"a\\u00a0b"}"""
        val root = OeaJson.objectOf(text)!!
        assertEquals("L'\u00e9t\u00e9 \"quoted\" \u00e9t\u00e9", OeaJson.string(root["title"]))
        assertEquals("a\u00a0b", OeaJson.string(root["nbsp"]))
    }

    @Test fun numbersKeepTheirValueAndTheirSign() {
        val list = OeaJson.arrayOf("""[0, -1, 12, 1.5, -0.25, 1e3, 2160]""")
        assertEquals(listOf<Any?>(0.0, -1.0, 12.0, 1.5, -0.25, 1000.0, 2160.0), list)
        assertEquals(-1L, OeaJson.long(list[1]))
        assertEquals("12", OeaJson.string(list[2]))
    }

    @Test fun aBrokenReplyIsMalformedRatherThanAPartialAnswer() {
        // Half a JSON document must never be read as if the missing half said
        // "nothing found": the caller has to be able to say the reply was broken.
        for (broken in listOf("""{"a":""", """{"a" 1}""", """[1,2""", """{"a":tru}""", "not json", """{"a":"\q"}""")) {
            var failed = false
            try {
                OeaJson.parse(broken)
            } catch (e: OeaJson.Malformed) {
                failed = true
            }
            assertTrue("'$broken' must be malformed", failed)
        }
        // Trailing junk after a complete value is malformed too.
        var trailing = false
        try {
            OeaJson.parse("""{"a":1} {"b":2}""")
        } catch (e: OeaJson.Malformed) {
            trailing = true
        }
        assertTrue(trailing)
    }

    @Test fun aMissingFieldIsNullNotAnException() {
        val root = OeaJson.objectOf("""{"data":[]}""")!!
        assertNull(OeaJson.string(root["nothing"]))
        assertNull(OeaJson.int(root["nothing"]))
        assertNull(OeaJson.bool(root["nothing"]))
        assertNull(OeaJson.objectOf("null"))
        // An API that sends nothing at all is an empty list, not a crash.
        assertEquals(emptyList<Any?>(), OeaJson.arrayOf(null))
        assertEquals(emptyMap<String, Any?>(), OeaJson.obj(null))
    }
}
