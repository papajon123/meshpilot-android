package ru.papajon.meshcentralmobile.mesh.amt

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.papajon.meshcentralmobile.mesh.MeshControlEvent.Nodes
import ru.papajon.meshcentralmobile.mesh.MeshControlParser

class AmtEventCoverageTest {
    private fun coverage(payload: String, advertisedLimit: Int? = 1): AmtEventCoverage {
        val frame = JSONObject(payload).put("action", "nodes")
        return AmtEventCoverage.read(frame, MeshControlParser.parse(frame) as Nodes, advertisedLimit)
    }

    @Test fun oneRowFirstAndLaterPagesHaveOnlyTheirOwnScope() {
        val page = coverage("""{"limit":1,"skip":1,"nodes":{"mesh//desk":[{"_id":"node//other"}]}}""")
        assertFalse(page.covers("node//desk"))
        assertTrue(page.covers("node//other"))
        assertEquals(AmtEventCoverage.Page(emptySet()), coverage("""{"limit":1,"skip":1,"nodes":{}}"""))
        assertEquals(AmtEventCoverage.Unrestricted, coverage("""{"limit":1,"skip":0,"nodes":{}}"""))
    }

    @Test fun lastKnownPageCannotProveCoverageOfAnInvalidReply() {
        assertEquals(AmtEventCoverage.Unknown, coverage("""{"limit":1,"skip":0,"result":"failed","nodes":{}}"""))
        assertEquals(AmtEventCoverage.Unknown, coverage("""{"limit":1,"skip":0,"nodes":{"mesh//desk":[{}]}}"""))
        assertEquals(AmtEventCoverage.Unknown, coverage("""{"nodes":{}}"""))
        assertEquals(AmtEventCoverage.Unrestricted, coverage("""{"nodes":{}}""", advertisedLimit = null))
    }
}
