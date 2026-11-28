package com.mahalaxmi.expiry.data

import android.content.Context
import com.mahalaxmi.expiry.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Imports public.MASTER and uploads explicitly selected local expiry records to the dedicated upload table. */
class SupabaseSyncRepository(context: Context, private val dao: ExpiryDao) {
    private val appContext = context.applicationContext
    private val baseUrl = BuildConfig.SUPABASE_URL.trim().trimEnd('/')
    private val apiKey = BuildConfig.SUPABASE_PUBLISHABLE_KEY.trim()

    data class SyncResult(val productsUpdated: Int, val message: String)
    data class SyncProgress(val completed: Int, val total: Int, val phase: String)
    data class UploadResult(val uploaded: Int, val message: String)

    /**
     * Uploads pending local rows to public.expiry_entry_uploads.
     * The stable local UUID is the conflict key, so retries are idempotent.
     * A row is marked SYNCED only after the server accepts the whole batch.
     */
    suspend fun uploadPendingEntries(): UploadResult = withContext(Dispatchers.IO) {
        check(baseUrl.startsWith("https://")) { "Supabase URL is not configured." }
        check(apiKey.isNotBlank()) { "Supabase publishable key is not configured." }

        var uploaded = 0
        while (true) {
            val attemptedAt = java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC).toString()
            val staleBefore = java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC)
                .minusMinutes(10).toString()
            val claimId = java.util.UUID.randomUUID().toString()
            val batch = dao.claimNextUploadBatch(claimId, attemptedAt, staleBefore)
            if (batch.isEmpty()) break

            try {
                val payload = JSONArray()
                batch.forEach { entry ->
                    payload.put(JSONObject().apply {
                        put("id", entry.id)
                        put("location", entry.store)
                        put("skucode", entry.skuCode)
                        put("skuname", entry.productName)
                        put("ean_sku_scanned", entry.scannedCode)
                        put("qty", entry.quantity)
                        put("expiry_date", if (entry.expiry == "NO EXPIRY") JSONObject.NULL else entry.expiryDate)
                        put("is_deleted", entry.deletedAt != null)
                        put("expiry", entry.expiry)
                        put("no_expiry_category", entry.noExpiryCategory)
                        put("category", entry.category)
                        put("date", runCatching { java.time.OffsetDateTime.parse(entry.createdAt).toLocalDate().toString() }.getOrDefault(entry.createdAt.take(10)))
                        put("time", runCatching { java.time.OffsetDateTime.parse(entry.createdAt).toLocalTime().withNano(0).toString() }.getOrDefault(""))
                        put("created_at", entry.createdAt)
                        put("deleted_at", entry.deletedAt ?: JSONObject.NULL)
                        put("session_start", entry.sessionStart)
                    })
                }
                execute(
                    "POST",
                    "/rest/v1/expiry_entry_uploads?on_conflict=id",
                    payload.toString(),
                    apiKey,
                    "resolution=merge-duplicates,return=minimal",
                    null
                )
                dao.markUploadClaimSynced(claimId)
                uploaded += batch.size
            } catch (error: Exception) {
                val reason = (error.message ?: error.javaClass.simpleName).take(1000)
                dao.releaseUploadClaimAfterFailure(claimId, reason, attemptedAt)
                throw error
            }
        }

        if (uploaded == 0) UploadResult(0, "No pending expiry entries to upload.")
        else UploadResult(uploaded, "Uploaded $uploaded expiry record(s) to Supabase.")
    }

    data class ReturnRule(
        val ruleType: String,
        val matchValue: String,
        val returnDays: Int,
        val priority: Int,
        val note: String?
    )

    /** Reads active category and brand return rules. Does not modify MASTER or expiry entries. */
    suspend fun fetchReturnRules(): List<ReturnRule> = withContext(Dispatchers.IO) {
        check(baseUrl.startsWith("https://")) { "Supabase URL is not configured." }
        check(apiKey.isNotBlank()) { "Supabase publishable key is not configured." }
        val rows = requestArray(
            "GET",
            "/rest/v1/expiry_return_rules?select=rule_type,match_value,return_days_before_expiry,priority,note&is_active=eq.true&order=priority.desc,match_value.asc",
            apiKey,
            "0-999"
        )
        buildList {
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val type = row.optString("rule_type").trim().lowercase()
                val value = row.optString("match_value").trim()
                val days = row.optInt("return_days_before_expiry", -1)
                if ((type == "category" || type == "brand") && value.isNotBlank() && days >= 0) {
                    add(ReturnRule(type, value, days, row.optInt("priority", 0), row.optString("note").takeIf { it.isNotBlank() && it != "null" }))
                }
            }
        }
    }

    suspend fun sync(onProgress: (SyncProgress) -> Unit = {}): SyncResult = withContext(Dispatchers.IO) {
        check(baseUrl.startsWith("https://")) { "Supabase URL is not configured. Set SUPABASE_URL in local.properties." }
        check(apiKey.isNotBlank()) { "Supabase publishable key is not configured. Set SUPABASE_PUBLISHABLE_KEY in local.properties." }
        val count = downloadProductMaster(apiKey, onProgress)
        onProgress(SyncProgress(count, count, "Complete"))
        SyncResult(count, "Import complete: $count master rows refreshed. Expiry entries remain on this device only.")
    }

    private suspend fun downloadProductMaster(accessToken: String, onProgress: (SyncProgress) -> Unit): Int {
        val raw = mutableListOf<ProductMasterEntity>()
        var offset = 0
        val pageSize = 1000
        val totalRows = fetchMasterRowCount(accessToken)
        onProgress(SyncProgress(0, totalRows, "Downloading master"))
        while (true) {
            // Do not sort by SkuCode: FCFS depends on the stacked source order.
            val rows = requestArray("GET", "/rest/v1/MASTER?select=SkuCode,SkuLongName,Catg",
                accessToken, "$offset-${offset + pageSize - 1}")
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val code = row.optString("SkuCode").trim()
                val name = row.optString("SkuLongName").trim()
                val category = row.optString("Catg").trim().takeIf { it.isNotBlank() && it != "null" }
                if (code.isNotBlank() && name.isNotBlank()) {
                    raw += ProductMasterEntity(scanCode = code, skuCode = code, skuName = name,
                        category = category, rowOrder = raw.size, isActive = true)
                }
            }
            onProgress(SyncProgress(raw.size, totalRows, "Downloading master"))
            if (rows.length() < pageSize) break
            offset += pageSize
        }
        check(raw.isNotEmpty()) {
            "Supabase returned no rows from public.MASTER. Check SELECT access; local master cache was preserved."
        }

        // The first row for a product name is the FCFS SKU; following same-name rows are EAN/barcode rows.
        // Keep all rows, including repeated names and codes, rather than deduplicating the master.
        val firstSkuByName = LinkedHashMap<String, String>()
        raw.forEach { row ->
            val key = row.skuName.trim().lowercase()
            if (key.isNotEmpty() && key !in firstSkuByName) firstSkuByName[key] = row.scanCode
        }
        onProgress(SyncProgress(raw.size, totalRows, "Preparing local master"))
        val mapped = raw.map { row ->
            row.copy(skuCode = firstSkuByName[row.skuName.trim().lowercase()] ?: row.scanCode)
        }
        dao.replaceProductMaster(mapped)
        onProgress(SyncProgress(mapped.size, totalRows, "Saving local master"))
        return mapped.size
    }

    private fun fetchMasterRowCount(accessToken: String): Int {
        val connection = (URL(baseUrl + "/rest/v1/MASTER?select=SkuCode").openConnection() as HttpURLConnection).apply {
            requestMethod = "HEAD"
            connectTimeout = 15000
            readTimeout = 30000
            setRequestProperty("apikey", apiKey)
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Prefer", "count=exact")
            setRequestProperty("Range-Unit", "items")
            setRequestProperty("Range", "0-0")
        }
        try {
            val status = connection.responseCode
            if (status !in 200..299) {
                val stream = connection.errorStream
                val details = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                throw IllegalStateException("Could not count master rows ($status): ${details.take(300)}")
            }
            val contentRange = connection.getHeaderField("Content-Range").orEmpty()
            val total = contentRange.substringAfterLast("/", "").toIntOrNull()
            if (total == null) throw IllegalStateException("Supabase did not return the master row count.")
            if (total == 0) throw IllegalStateException("Supabase MASTER is empty. Upload the CSV, then sync again.")
            return total
        } finally {
            connection.disconnect()
        }
    }

    private fun requestJson(method: String, path: String, body: JSONObject?, bearer: String, prefer: String? = null): JSONObject {
        val response = execute(method, path, body?.toString(), bearer, prefer, null)
        return if (response.isBlank()) JSONObject() else JSONObject(response)
    }

    private fun requestArray(method: String, path: String, bearer: String, range: String): JSONArray =
        JSONArray(execute(method, path, null, bearer, null, range))

    private fun execute(method: String, path: String, body: String?, bearer: String, prefer: String?, range: String?): String {
        val connection = (URL(baseUrl + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 15000
            readTimeout = 30000
            setRequestProperty("apikey", apiKey)
            setRequestProperty("Authorization", "Bearer $bearer")
            setRequestProperty("Accept", "application/json")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            if (prefer != null) setRequestProperty("Prefer", prefer)
            if (range != null) {
                setRequestProperty("Range-Unit", "items")
                setRequestProperty("Range", range)
            }
        }
        try {
            if (body != null) connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) throw IllegalStateException("Supabase request failed ($status): ${response.take(500)}")
            return response
        } finally {
            connection.disconnect()
        }
    }
}
