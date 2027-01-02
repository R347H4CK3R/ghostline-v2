package dev.dell.rsv

import org.json.JSONArray
import org.json.JSONObject

/** Local app-private queue metadata only: canonical video IDs, opaque jobs, export receipts.
 * No connection secrets or raw uploaded filenames are stored in this record. */
internal object BatchPersistence {
    private fun keys(o: JSONObject, vararg expected: String) {
        require(o.keys().asSequence().toSet() == expected.toSet())
    }
    private fun nullable(o: JSONObject, key: String): String? = if (o.isNull(key)) null else o.getString(key)
    fun encode(q: BatchQueue): String = JSONObject()
        .put("version", 3).put("batch", q.batchId()).put("pause", q.pauseJob() ?: JSONObject.NULL)
        .put("entries", JSONArray().apply {
            q.entries().forEach { entry ->
                put(JSONObject().put("source", entry.sourceId()).put("request", entry.requestId())
                    .put("phase", entry.phase().name).put("job", entry.jobId() ?: JSONObject.NULL)
                    .put("prior", JSONArray(entry.priorJobs()))
                    .put("exports", JSONArray().apply {
                        entry.exports().forEach { e -> put(JSONObject().put("slot",e.slot())
                            .put("label",e.label()).put("version",e.version()).put("sha",e.sha()).put("bytes",e.bytes()).put("libraryVoice",e.libraryVoice() ?: JSONObject.NULL)
                            .put("marker",e.marker() ?: JSONObject.NULL).put("attempt",e.attempt() ?: JSONObject.NULL).put("event",e.eventId() ?: JSONObject.NULL)) }
                    }))
            }
        }).toString().also { require(BatchQueue.recordSizeAllowed(it.length)) }
    fun decode(raw: String): BatchQueue {
        require(BatchQueue.recordSizeAllowed(raw.length))
        val o = JSONObject(raw); keys(o,"version","batch","entries","pause")
        require(o.getInt("version") == 3)
        val e = o.getJSONArray("entries")
        require(e.length() in 1..BatchQueue.MAX)
        val entries = List(e.length()) { i ->
            val x=e.getJSONObject(i); keys(x,"source","request","phase","job","prior","exports")
            val prior=x.getJSONArray("prior");require(prior.length()<=32)
            val results=x.getJSONArray("exports");require(results.length()<=BatchQueue.MAX_EXPORTS)
            val exports=List(results.length()) { k ->
                val v=results.getJSONObject(k);keys(v,"slot","label","version","sha","bytes","libraryVoice","marker","attempt","event")
                BatchQueue.Export(v.getString("slot"),v.getString("label"),v.getString("version"),v.getString("sha"),v.getLong("bytes"),
                    nullable(v,"libraryVoice"),nullable(v,"marker"),nullable(v,"attempt"),nullable(v,"event"))
            }
            BatchQueue.Entry(x.getString("source"),x.getString("request"),BatchQueue.Phase.valueOf(x.getString("phase")),
                if(x.isNull("job")) null else x.getString("job"),List(prior.length()) { prior.getString(it) },exports)
        }
        return BatchQueue(o.getString("batch"),entries,if(o.isNull("pause")) null else o.getString("pause"))
    }
}
