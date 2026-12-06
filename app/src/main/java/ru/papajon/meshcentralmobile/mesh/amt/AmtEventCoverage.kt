package ru.papajon.meshcentralmobile.mesh.amt

import org.json.JSONArray
import org.json.JSONObject
import ru.papajon.meshcentralmobile.mesh.MeshControlEvent.Nodes

/** A successful `nodes` callback replaces MeshCentral's visible-device event coverage on this socket. */
internal sealed interface AmtEventCoverage {
    data object Unknown : AmtEventCoverage
    data object Unrestricted : AmtEventCoverage
    data class Page(val ids: Set<String>) : AmtEventCoverage

    fun covers(nodeId: String): Boolean = this == Unrestricted || this is Page && nodeId in ids

    companion object {
        /** A singular first page either includes its ID or is short enough to clear the filter. */
        fun preservesTarget(request: JSONObject, targetId: String, currentLimit: Int?, serverLimit: Int?): Boolean {
            val id = request.opt("id") as? String ?: return false
            if (!id.startsWith("node/") || (request.opt("skip") as? Number)?.toDouble() != 0.0) return false
            if (id == targetId) return true
            val requested = (request.opt("limit") as? Number)?.toInt()?.takeIf { it > 0 }
            val limit = requested ?: currentLimit ?: return false
            return minOf(limit, serverLimit ?: limit) > 1
        }

        fun read(frame: JSONObject, result: Nodes, advertisedLimit: Int?): AmtEventCoverage {
            if (frame.has("result") && !result.result.equals("ok", true)) return Unknown
            val rows = when (val payload = frame.opt("nodes")) {
                is JSONArray -> listOf(payload)
                is JSONObject -> payload.keys().asSequence().toList().map { payload.optJSONArray(it) ?: return Unknown }
                else -> return Unknown
            }
            val ids = mutableSetOf<String>()
            for (page in rows) for (index in 0 until page.length()) {
                val id = page.optJSONObject(index)?.opt("_id") as? String ?: return Unknown
                if (!id.startsWith("node/")) return Unknown
                ids += id
            }
            if (result.limit == null) {
                return if (!frame.has("limit") && !frame.has("skip") && advertisedLimit == null) Unrestricted else Unknown
            }
            if ((frame.opt("limit") as? Number)?.toDouble() != result.limit.toDouble()) return Unknown
            // Docs may include additional records the client cannot classify. Count the raw rows.
            if ((frame.opt("skip") as? Number)?.toDouble() == 0.0 && rows.sumOf { it.length() } < result.limit)
                return Unrestricted
            return Page(ids)
        }
    }
}
