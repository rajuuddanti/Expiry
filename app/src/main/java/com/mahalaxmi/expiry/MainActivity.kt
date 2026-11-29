package com.mahalaxmi.expiry

import android.os.Bundle
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.media.AudioManager
import android.media.ToneGenerator
import android.widget.Toast
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.mahalaxmi.expiry.data.ExpiryDatabase
import com.mahalaxmi.expiry.data.ExpiryEntryEntity
import com.mahalaxmi.expiry.data.SupabaseSyncRepository
import com.mahalaxmi.expiry.data.StoreAccessClient
import com.mahalaxmi.expiry.data.ArchiveSyncRepository
import com.mahalaxmi.expiry.data.ArchiveEntryEntity
import com.mahalaxmi.expiry.data.archiveBusinessDate
import com.mahalaxmi.expiry.data.ExpirySyncWorker
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val MahalaxmiRed = Color(0xFFB71C1C)
private val IndiaZone = ZoneId.of("Asia/Kolkata")
private enum class AppScreen { Scan, Lookup, History, Archive, Settings }

private data class InspectionScheduleRow(val date: LocalDate, val category: String, val cycleDays: Int) {
    val baseCategory: String get() = category.substringBefore("(").trim().uppercase()
}

private fun loadInspectionSchedule(activity: ComponentActivity): List<InspectionScheduleRow> = runCatching {
    val json = org.json.JSONArray(activity.assets.open("inspection_schedule.json").bufferedReader().use { it.readText() })
    buildList {
        for (i in 0 until json.length()) {
            val row = json.getJSONObject(i)
            val date = runCatching { LocalDate.parse(row.getString("date")) }.getOrNull() ?: continue
            val category = row.optString("category").trim()
            val cycle = row.optInt("cycleDays", 0)
            if (category.isNotBlank() && cycle > 0) add(InspectionScheduleRow(date, category, cycle))
        }
    }
}.getOrDefault(emptyList())

/** Preserve the supplied calendar. Beyond its end, continue category cycles, at most two per day. */
private fun scheduledRowsForDate(source: List<InspectionScheduleRow>, target: LocalDate): List<InspectionScheduleRow> {
    if (source.isEmpty()) return emptyList()
    val exact = source.filter { it.date == target }
    if (exact.isNotEmpty() || target <= source.maxOf { it.date }) return exact
    data class CycleState(val category: String, val cycleDays: Int, var nextDue: LocalDate)
    val latest = source.groupBy { it.baseCategory }.mapNotNull { (_, rows) ->
        val last = rows.maxByOrNull { it.date } ?: return@mapNotNull null
        CycleState(last.baseCategory, last.cycleDays, last.date.plusDays(last.cycleDays.toLong()))
    }.toMutableList()
    var day = source.maxOf { it.date }.plusDays(1)
    var result = emptyList<InspectionScheduleRow>()
    while (day <= target) {
        val due = latest.filter { !it.nextDue.isAfter(day) }
            .sortedWith(compareBy<CycleState> { it.nextDue }.thenBy { it.category }).take(2)
        result = due.map { InspectionScheduleRow(day, it.category, it.cycleDays) }
        due.forEach { it.nextDue = day.plusDays(it.cycleDays.toLong()) }
        day = day.plusDays(1)
    }
    return result
}

private fun normalizedRuleName(value: String): String = value.uppercase().filter { it.isLetterOrDigit() }

private fun masterCategoryAliases(value: String): List<String> {
    val key = normalizedRuleName(value)
    return when (key) {
        "CHOCOLATES", "CHOCLATES" -> listOf("CHOCLATES", "CHOCOLATES")
        "DEOSANDSPRAYS" -> listOf("DEOS  AND SPRAYS")
        "HEALTHANDOTC" -> listOf("HEALTH  AND  OTC")
        "HOUSEANDKITCHENCLEANING" -> listOf("HOUSE  AND  KITCHEN CLEANING")
        "JAMSANDSAUCES" -> listOf("JAMS  AND  SAUCES")
        "NOODLESANDPASTA" -> listOf("NOODLES  AND  PASTA")
        "DAIRYFOODS" -> listOf("DAIRY FOODS", "GHEES")
        else -> listOf(value.trim())
    }
}

private fun scheduleMasterCategoryKeys(row: InspectionScheduleRow): List<String> {
    val base = row.category.substringBefore("(").trim()
    return base.split("/", "&").flatMap(::masterCategoryAliases).distinctBy { normalizedRuleName(it) }
}

private fun categoryRuleFor(category: String, rules: List<SupabaseSyncRepository.ReturnRule>): SupabaseSyncRepository.ReturnRule? {
    val categoryRules = rules.filter { it.ruleType == "category" }
    val categoryKey = normalizedRuleName(category)

    // Return-day rules always belong to the exact category. In particular,
    // DAIRY FOODS and GHEES must never borrow each other's return-day values.
    val exactMatch = categoryRules.firstOrNull {
        normalizedRuleName(it.matchValue) == categoryKey
    }
    if (exactMatch != null) return exactMatch

    // The only return-rule spelling fallback is the known MASTER typo:
    // CHOCOLATES in the schedule may be stored as CHOCLATES in MASTER/rules.
    // BISCUITS, DAIRY FOODS and GHEES always require their own exact rules.
    val isChocolateSpelling = categoryKey == "CHOCOLATES" || categoryKey == "CHOCLATES"
    if (!isChocolateSpelling) return null

    return categoryRules.firstOrNull {
        val ruleKey = normalizedRuleName(it.matchValue)
        ruleKey == "CHOCOLATES" || ruleKey == "CHOCLATES"
    }
}

private fun scheduleRowForMasterCategory(
    category: String,
    rows: List<InspectionScheduleRow>
): InspectionScheduleRow? {
    val key = normalizedRuleName(category)
    return rows.firstOrNull { row -> scheduleMasterCategoryKeys(row).any { normalizedRuleName(it) == key } }
}

class MainActivity : ComponentActivity() {
    private var feedbackToneGenerator: ToneGenerator? = null

    private fun vibrateFeedback(durationMs: Long = 90L) {
        val vibrator = getSystemService(Vibrator::class.java) ?: return
        if (!vibrator.hasVibrator()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(durationMs)
        }
    }

    private fun playFeedbackTone(tone: Int) {
        runCatching {
            val generator = feedbackToneGenerator ?: ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
                .also { feedbackToneGenerator = it }
            generator.startTone(tone, 180)
        }
    }

    private fun blockedEntryFeedback() {
        playFeedbackTone(ToneGenerator.TONE_PROP_NACK)
        vibrateFeedback(180L)
    }

    private fun deleteEntryFeedback() {
        playFeedbackTone(ToneGenerator.TONE_SUP_ERROR)
        vibrateFeedback(220L)
    }

    override fun onDestroy() {
        feedbackToneGenerator?.release()
        feedbackToneGenerator = null
        super.onDestroy()
    }

    private var scannedValue by mutableStateOf("")
    private fun shareCsv(entries: List<ExpiryEntryEntity>) {
        fun escape(value: String): String = "\"" + value.replace("\"", "\"\"").replace("\\n", " ") + "\""
        fun parsedTimestamp(value: String): java.time.OffsetDateTime? =
            runCatching { java.time.OffsetDateTime.parse(value) }.getOrNull()
        val header = listOf("Location", "SKU Code", "SKU Name", "Ean/SKU Scanned", "Qty", "Expiry Date", "Category", "Date", "Time", "Expiry Status")
        val rows = entries.map { entry ->
            val timestamp = parsedTimestamp(entry.createdAt)
            listOf(
                entry.store, entry.skuCode, entry.productName, entry.scannedCode,
                entry.quantity.toString(), entry.expiryDate, entry.category,
                timestamp?.toLocalDate()?.toString() ?: entry.createdAt.take(10),
                timestamp?.toLocalTime()?.withNano(0)?.toString() ?: "", entry.expiry
            )
        }
        val csv = (listOf(header) + rows).joinToString("\r\n") { row -> row.joinToString(",") { escape(it) } }
        val dir = File(cacheDir, "exports").apply { mkdirs() }
        fun filenamePart(value: String): String =
            value.trim()
                .replace(Regex("[^A-Za-z0-9]+"), "-")
                .trim('-')
                .ifBlank { "Unknown" }
        val storeName = entries.firstOrNull()?.store ?: "Unknown-Store"
        val categories = entries.map { it.category.trim() }
            .filter { it.isNotBlank() }
            .distinctBy { it.lowercase() }
        val categoryName = when (categories.size) {
            0 -> "Uncategorised"
            1 -> categories.first()
            else -> "Multiple-Categories"
        }
        val exportDate = LocalDate.now(IndiaZone).format(DateTimeFormatter.ISO_DATE)
        val fileName = "${filenamePart(storeName)}_${filenamePart(categoryName)}-$exportDate.csv"
        val file = File(dir, fileName)
        file.writeText(csv, Charsets.UTF_8)
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_SUBJECT, "Mahalaxmi Expiry Check")
            putExtra(Intent.EXTRA_TEXT, "Expiry check export attached.")
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Share expiry CSV"))
    }
    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("expiry_manager", MODE_PRIVATE)
        val database = ExpiryDatabase.getInstance(applicationContext)
        val dao = database.expiryDao()

        // Run a one-time sync when online, then retry periodically on connected networks.
        val networkConstraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val initialSync = OneTimeWorkRequestBuilder<ExpirySyncWorker>()
            .setConstraints(networkConstraints)
            .build()
        val periodicSync = PeriodicWorkRequestBuilder<ExpirySyncWorker>(24, TimeUnit.HOURS)
            .setConstraints(networkConstraints)
            .build()
        WorkManager.getInstance(applicationContext).enqueueUniqueWork(
            "expiry-initial-sync",
            ExistingWorkPolicy.KEEP,
            initialSync
        )
        WorkManager.getInstance(applicationContext).enqueueUniquePeriodicWork(
            "expiry-periodic-sync",
            ExistingPeriodicWorkPolicy.KEEP,
            periodicSync
        )

        setContent {
            val scope = rememberCoroutineScope()
            val entries by dao.observeEntries().collectAsState(initial = emptyList())
            val currentSessionDate = run {
                val now = LocalDateTime.now(IndiaZone)
                if (now.hour < 15) now.toLocalDate().minusDays(1) else now.toLocalDate()
            }
            val currentSessionEntries = remember(entries, currentSessionDate) {
                entries.filter { entry ->
                    val entrySessionDate = runCatching {
                        java.time.OffsetDateTime.parse(entry.sessionStart).atZoneSameInstant(IndiaZone).toLocalDate()
                    }.getOrElse {
                        runCatching {
                            val created = java.time.OffsetDateTime.parse(entry.createdAt).atZoneSameInstant(IndiaZone).toLocalDateTime()
                            if (created.hour < 15) created.toLocalDate().minusDays(1) else created.toLocalDate()
                        }.getOrNull()
                    }
                    entrySessionDate == currentSessionDate
                }
            }
            val syncRepository = remember { SupabaseSyncRepository(applicationContext, dao) }
            val storeAccessClient = remember { StoreAccessClient(applicationContext) }
            val archiveRepository = remember { ArchiveSyncRepository(applicationContext, dao) }
            val archiveEntries by dao.observeArchiveEntries().collectAsState(initial = emptyList())
            var syncMessage by remember { mutableStateOf("Not synced yet") }
            var lastMasterSync by remember { mutableStateOf(prefs.getString("master_last_sync", null)) }
            var cooldownClock by remember { mutableStateOf(LocalDateTime.now(IndiaZone)) }
            LaunchedEffect(lastMasterSync) {
                while (true) {
                    cooldownClock = LocalDateTime.now(IndiaZone)
                    delay(60_000L)
                }
            }
            val syncUnlockAt = remember(lastMasterSync) {
                lastMasterSync?.let { value ->
                    runCatching { LocalDateTime.parse(value).plusDays(20) }.getOrNull()
                }
            }
            val syncCooldownActive = syncUnlockAt?.isAfter(cooldownClock) == true
            val syncCooldownLabel = remember(syncUnlockAt, cooldownClock) {
                val unlockAt = syncUnlockAt
                if (unlockAt == null || !unlockAt.isAfter(cooldownClock)) "" else {
                    val remaining = Duration.between(cooldownClock, unlockAt)
                    val days = remaining.toDays()
                    val hours = remaining.minusDays(days).toHours()
                    "SYNC AVAILABLE IN " + days + "D " + hours + "H"
                }
            }
            val lastMasterSyncLabel = remember(lastMasterSync) {
                val syncedAt = lastMasterSync?.let { runCatching { LocalDateTime.parse(it) }.getOrNull() }
                if (syncedAt == null) {
                    "NOT YET SYNCED"
                } else {
                    "LAST SYNCED: " + syncedAt.atZone(IndiaZone)
                        .format(DateTimeFormatter.ofPattern("d MMM yyyy - h:mm a", java.util.Locale.ENGLISH))
                        .uppercase(java.util.Locale.ENGLISH)
                }
            }
            var isSyncing by remember { mutableStateOf(false) }
            var syncCompleted by remember { mutableIntStateOf(0) }
            var syncTotal by remember { mutableIntStateOf(0) }
            var syncPhase by remember { mutableStateOf("") }
            var isUploading by remember { mutableStateOf(false) }
            var uploadMessage by remember { mutableStateOf("Expiry entries have not been uploaded yet.") }
            var store by remember { mutableStateOf(prefs.getString("store", "") ?: "") }
            var loginMobile by remember { mutableStateOf("") }
            var loginPassword by remember { mutableStateOf("") }
            var loginError by remember { mutableStateOf("") }
            var loginBusy by remember { mutableStateOf(false) }
            var showLoginDialog by remember { mutableStateOf(!storeAccessClient.hasSession()) }
            var pendingSwitchChallenge by remember { mutableStateOf("") }
            var pendingSwitchFromStore by remember { mutableStateOf("") }
            var pendingSwitchFromDevice by remember { mutableStateOf("") }
            var pendingSwitchToStore by remember { mutableStateOf("") }
            var switchCountdown by remember { mutableIntStateOf(30) }
            var showStoreSwitchDialog by remember { mutableStateOf(false) }
            var showStoreSwitchPinDialog by remember { mutableStateOf(false) }
            var storeSwitchPin by remember { mutableStateOf("") }
            var archiveSyncBusy by remember { mutableStateOf(false) }
            var showArchiveSyncConfirm by remember { mutableStateOf(false) }
            var archiveSyncProgress by remember { mutableStateOf("") }
            var archiveSyncMessage by remember { mutableStateOf("Archive is stored locally. Download the archive once on this installation.") }
            var archiveDownloadCompleted by remember { mutableStateOf(prefs.getBoolean("archive_download_completed", false)) }
            var archiveSearch by remember { mutableStateOf("") }
            var archiveDate by remember { mutableStateOf("") }
            var archiveCategorySelection by remember { mutableStateOf(setOf<String>()) }
            var showArchiveCategoryPicker by remember { mutableStateOf(false) }
            var showNoExpiryCategoryDialog by remember { mutableStateOf(false) }
            var showNoExpiryConfirmDialog by remember { mutableStateOf(false) }
            var showNoExpiryAlreadyDialog by remember { mutableStateOf(false) }
            var selectedNoExpiryCategory by remember { mutableStateOf("") }
            var pendingNoExpiryCategory by remember { mutableStateOf("") }
            var categoryMismatchPending by remember { mutableStateOf(false) }
            var screen by remember { mutableStateOf(AppScreen.Scan) }
            var showExitDialog by remember { mutableStateOf(false) }
            var code by remember { mutableStateOf("") }
            var name by remember { mutableStateOf("") }
            var ean by remember { mutableStateOf("") }
            var category by remember { mutableStateOf("") }
            var qty by remember { mutableStateOf("") }
            var expiry by remember { mutableStateOf(LocalDate.now(IndiaZone).format(DateTimeFormatter.ISO_DATE)) }
            var message by remember { mutableStateOf("") }
            var lookupQuery by remember { mutableStateOf("") }
            var lookupResults by remember { mutableStateOf(emptyList<com.mahalaxmi.expiry.data.ProductMasterEntity>()) }
            var todayCategoryProducts by remember { mutableStateOf(emptyList<com.mahalaxmi.expiry.data.ProductMasterEntity>()) }
            var pendingDelete by remember { mutableStateOf<ExpiryEntryEntity?>(null) }
            var selectedHistoryEntry by remember { mutableStateOf<ExpiryEntryEntity?>(null) }
            var lookupMessage by remember { mutableStateOf("Search by product name, SKU code, or EAN/barcode.") }
            var showReturnRules by remember { mutableStateOf(false) }
            var returnRules by remember { mutableStateOf(emptyList<SupabaseSyncRepository.ReturnRule>()) }
            var returnRulesLoading by remember { mutableStateOf(false) }
            var returnRulesError by remember { mutableStateOf("") }
            var updateInfo by remember { mutableStateOf<AppUpdate?>(null) }
            var updateDialogOpen by remember { mutableStateOf(false) }
            var updateChecking by remember { mutableStateOf(false) }
            var updateDownloading by remember { mutableStateOf(false) }
            var updateProgress by remember { mutableIntStateOf(0) }
            var updateStatus by remember { mutableStateOf("Check whether a newer app version is available.") }
            var downloadedUpdateApk by remember { mutableStateOf<File?>(null) }
            LaunchedEffect(syncRepository) {
                runCatching { syncRepository.fetchReturnRules() }
                    .onSuccess { returnRules = it }
                    .onFailure { returnRulesError = it.message ?: "Could not load Supabase return rules." }
            }
            // Report the installed APK on launch without interrupting the saved store session.
            // Retry transient network/server failures; never clear or replace the saved session.
            LaunchedEffect(storeAccessClient) {
                if (storeAccessClient.hasSession()) {
                    var lastError: Throwable? = null
                    repeat(3) { attempt ->
                        val result = runCatching { storeAccessClient.reportInstalledVersion() }
                        if (result.isSuccess) {
                            android.util.Log.i(
                                "ExpiryVersionReport",
                                "Installed version reported: ${result.getOrNull()?.optString("version")}"
                            )
                            return@LaunchedEffect
                        }
                        lastError = result.exceptionOrNull()
                        android.util.Log.w(
                            "ExpiryVersionReport",
                            "Version report attempt ${attempt + 1}/3 failed",
                            lastError
                        )
                        if (attempt < 2) delay(5_000L * (attempt + 1))
                    }
                }
            }
            LaunchedEffect(Unit) {
                delay(1200L)
                runCatching { AppUpdateManager.checkForUpdate() }
                    .onSuccess { available ->
                        if (available != null) {
                            updateInfo = available
                            updateStatus = "Version ${available.versionName} is available."
                            updateDialogOpen = true
                        }
                    }
            }

            // Daily category assignment comes from the inspection calendar.
            // Return-day values remain exclusively in Supabase expiry_return_rules.
            val inspectionSchedule = remember { loadInspectionSchedule(this@MainActivity) }
            val todaySchedule = remember(currentSessionDate, inspectionSchedule) {
                scheduledRowsForDate(inspectionSchedule, currentSessionDate)
            }
            val scheduledSupabaseCategories = remember(todayCategoryProducts) {
                todayCategoryProducts.mapNotNull { it.category?.trim()?.takeIf(String::isNotBlank) }
                    .distinctBy { normalizedRuleName(it) }
            }

            LaunchedEffect(scannedValue) {
                if (scannedValue.isNotBlank()) {
                    code = scannedValue.trim()
                    ean = ""
                    category = ""
                    name = ""
                    scannedValue = ""
                }
            }

            LaunchedEffect(todaySchedule, lastMasterSync) {
                val categoryKeys = todaySchedule.flatMap(::scheduleMasterCategoryKeys)
                    .distinctBy { normalizedRuleName(it) }
                todayCategoryProducts = if (categoryKeys.isEmpty()) emptyList() else
                    runCatching { dao.getProductsForCategories(categoryKeys.map { it.uppercase() }) }
                        .getOrDefault(emptyList())
            }

            LaunchedEffect(code) {
                // SKU/barcode input is the lookup source. Never retain the previous product
                // name or invent an EAN when the current code has no match.
                name = ""
                ean = ""
                category = ""
                val lookupCode = code.trim()
                if (lookupCode.isNotBlank()) {
                    val matchedProduct = runCatching { dao.findProductByScanCode(lookupCode) }.getOrNull()
                        ?: runCatching { dao.findProductBySku(lookupCode) }.getOrNull()
                    if (matchedProduct != null) {
                        name = matchedProduct.skuName
                        category = matchedProduct.category.orEmpty()
                        // MASTER has no dedicated EAN column, so leave EAN blank unless a
                        // genuine barcode mapping is available from a separate source.
                    }
                }
            }

            fun saveNoExpiryEntry(selectedCategory: String) {
                if (store.isBlank()) {
                    message = "Please select your store first."
                    return
                }
                scope.launch {
                    val now = LocalDateTime.now(IndiaZone)
                    val sessionDate = if (now.hour < 15) now.toLocalDate().minusDays(1) else now.toLocalDate()
                    val session = sessionDate.atTime(15, 0).atZone(IndiaZone).toOffsetDateTime().toString()
                    // An active expiry entry proves that this category has expiry today.
                    // Staff must delete its active entries from History before marking NO EXPIRY.
                    val existingExpiryEntries = currentSessionEntries.filter { entry ->
                        entry.store.equals(store, ignoreCase = true) &&
                            !entry.expiry.equals("NO EXPIRY", ignoreCase = true) &&
                            normalizedRuleName(entry.category) == normalizedRuleName(selectedCategory)
                    }
                    if (existingExpiryEntries.isNotEmpty()) {
                        message = "$selectedCategory already has active expiry entries today. Delete them from History before marking NO EXPIRY."
                        return@launch
                    }
                    if (dao.activeNoExpiryCount(store, session, selectedCategory) > 0) {
                        message = "Already marked NO EXPIRY for $selectedCategory today."
                        return@launch
                    }
                    dao.insertEntry(ExpiryEntryEntity(
                        id = java.util.UUID.randomUUID().toString(), store = store,
                        skuCode = "", productName = "", scannedCode = "", category = "",
                        quantity = 0, expiryDate = "", sessionStart = session,
                        createdAt = now.atZone(IndiaZone).toOffsetDateTime().toString(),
                        expiry = "NO EXPIRY", noExpiryCategory = selectedCategory
                    ))
                    message = "NO EXPIRY FOUND for $selectedCategory saved in History."
                    try {
                        val result = syncRepository.uploadPendingEntries()
                        uploadMessage = result.message
                        message = "NO EXPIRY FOUND for $selectedCategory saved. " + result.message
                    } catch (error: Exception) {
                        uploadMessage = "Confirmation saved locally; upload pending."
                        val retryRequest = OneTimeWorkRequestBuilder<ExpirySyncWorker>().setConstraints(networkConstraints).build()
                        WorkManager.getInstance(applicationContext).enqueueUniqueWork("expiry-auto-upload-retry", ExistingWorkPolicy.KEEP, retryRequest)
                    }
                }
            }

            fun saveExpiryEntry() {
                val q = qty.toIntOrNull()
                val validDate = runCatching { LocalDate.parse(expiry) }.isSuccess
                if (store.isBlank()) {
                    message = "Please select your store in Settings."
                } else if (code.isBlank() || name.isBlank() || q == null || q <= 0 || !validDate) {
                    message = "Enter product, quantity and expiry date correctly."
                } else {
                    scope.launch {
                        val matchedProduct = runCatching { dao.findProductByScanCode(code.trim()) }.getOrNull()
                            ?: runCatching { dao.findProductBySku(code.trim()) }.getOrNull()
                        val now = LocalDateTime.now(IndiaZone)
                        val sessionDate = if (now.hour < 15) now.toLocalDate().minusDays(1) else now.toLocalDate()
                        val session = sessionDate.atTime(15, 0).atZone(IndiaZone).toOffsetDateTime().toString()
                        val entryCategory = matchedProduct?.category.orEmpty()
                        // One scheduled category marked NO EXPIRY blocks all entries.
                        // With two scheduled categories, one mark blocks only that category;
                        // both marks block all entries for this 3 PM business day.
                        val markedScheduledCategories = scheduledSupabaseCategories.filter { scheduledCategory ->
                            dao.activeNoExpiryCount(store, session, scheduledCategory) > 0
                        }
                        val allEntriesBlocked = when (scheduledSupabaseCategories.size) {
                            1 -> markedScheduledCategories.isNotEmpty()
                            2 -> markedScheduledCategories.size == 2
                            else -> false
                        }
                        val entryCategoryIsMarked = entryCategory.isNotBlank() &&
                            markedScheduledCategories.any {
                                normalizedRuleName(it) == normalizedRuleName(entryCategory)
                            }
                        when {
                            allEntriesBlocked -> {
                                blockedEntryFeedback()
                                message = if (scheduledSupabaseCategories.size == 1) {
                                    "NO EXPIRY is already marked for ${scheduledSupabaseCategories.first()}. All expiry entries are blocked for this business day."
                                } else {
                                    "NO EXPIRY is marked for both scheduled categories. All expiry entries are blocked for this business day."
                                }
                                return@launch
                            }
                            entryCategoryIsMarked -> {
                                blockedEntryFeedback()
                                message = "NO EXPIRY is already marked for $entryCategory. Entries for this category are blocked today."
                                return@launch
                            }
                        }
                        dao.insertEntry(
                            ExpiryEntryEntity(
                                id = java.util.UUID.randomUUID().toString(),
                                store = store,
                                skuCode = matchedProduct?.skuCode ?: code.trim(),
                                productName = name.trim(),
                                scannedCode = code.trim(),
                                category = entryCategory,
                                quantity = q,
                                expiryDate = expiry,
                                sessionStart = session,
                                createdAt = now.atZone(IndiaZone).toOffsetDateTime().toString()
                            )
                        )
                        code = ""; name = ""; ean = ""; category = ""; qty = ""
                        message = "Entry saved locally. Uploading automatically…"
                        if (!isUploading) {
                            isUploading = true
                            try {
                                val result = syncRepository.uploadPendingEntries()
                                uploadMessage = result.message
                                message = if (result.uploaded > 0) {
                                    "Entry saved and uploaded automatically."
                                } else {
                                    "Entry saved locally. ${result.message}"
                                }
                            } catch (error: Exception) {
                                uploadMessage = "Automatic upload pending: ${error.message ?: "No connection"}"
                                message = "Entry saved locally. Upload will retry when connected."
                                val retryRequest = OneTimeWorkRequestBuilder<ExpirySyncWorker>()
                                    .setConstraints(networkConstraints)
                                    .build()
                                WorkManager.getInstance(applicationContext).enqueueUniqueWork(
                                    "expiry-auto-upload-retry",
                                    ExistingWorkPolicy.KEEP,
                                    retryRequest
                                )
                            } finally {
                                isUploading = false
                            }
                        }
                    }
                }
            }

            MaterialTheme {
                if (showArchiveSyncConfirm) {
                    AlertDialog(
                        onDismissRequest = { showArchiveSyncConfirm = false },
                        title = { Text("Sync Data Archive?") },
                        text = { Text("This will download the latest 90 days of eligible records for $store to this device. Continue?") },
                        confirmButton = {
                            TextButton(onClick = {
                                showArchiveSyncConfirm = false
                                if (!archiveSyncBusy) scope.launch {
                                    archiveSyncBusy = true; archiveSyncProgress = "Starting archive sync…"
                                    try {
                                        val result = archiveRepository.sync { progress ->
                                            archiveSyncProgress = "${progress.phase}: ${progress.downloaded} received • ${progress.inserted} new"
                                        }
                                        archiveSyncMessage = result.message
                                        // Hide the one-time action only after a successful download.
                                        prefs.edit().putBoolean("archive_download_completed", true).apply()
                                        archiveDownloadCompleted = true
                                    } catch (error: Exception) {
                                        archiveSyncMessage = "Sync incomplete. ${error.message ?: "Please try again."}"
                                    } finally { archiveSyncBusy = false; archiveSyncProgress = "" }
                                }
                            }) { Text("DOWNLOAD NOW", color = MahalaxmiRed) }
                        },
                        dismissButton = { TextButton(onClick = { showArchiveSyncConfirm = false }) { Text("CANCEL") } }
                    )
                }
                if (showLoginDialog) {
                    AlertDialog(
                        onDismissRequest = { /* Login is mandatory until a store account is authenticated. */ },
                        title = { Text("Store Login", color = MahalaxmiRed, fontWeight = FontWeight.Bold) },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Sign in using the mobile number and password assigned to your store.", fontSize = 13.sp)
                                OutlinedTextField(value = loginMobile, onValueChange = { loginMobile = it.filter(Char::isDigit).take(10) }, label = { Text("Mobile Number") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone), modifier = Modifier.fillMaxWidth())
                                OutlinedTextField(value = loginPassword, onValueChange = { loginPassword = it }, label = { Text("Password") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), modifier = Modifier.fillMaxWidth())
                                if (loginError.isNotBlank()) Text(loginError, color = MahalaxmiRed, fontSize = 12.sp)
                            }
                        },
                        confirmButton = {
                            Button(enabled = !loginBusy && loginMobile.length == 10 && loginPassword.isNotBlank(), onClick = {
                                scope.launch {
                                    loginBusy = true; loginError = ""
                                    try {
                                        val result = storeAccessClient.authenticate(loginMobile, loginPassword)
                                        if (result.requiresStoreSwitch) { pendingSwitchChallenge = result.challengeToken; showLoginDialog = false; pendingSwitchFromStore = result.fromStore; pendingSwitchFromDevice = result.fromDeviceId; pendingSwitchToStore = result.toStore; switchCountdown = 30; showStoreSwitchDialog = true }
                                        else { val session = result.session ?: error("Store login did not complete."); store = session.storeName; prefs.edit().putString("store", session.storeName).apply(); loginPassword = ""; showLoginDialog = false; if (screen == AppScreen.Archive) archiveSyncMessage = "Signed in as ${session.storeName}. Tap SYNC to recover records." }
                                    } catch (error: Exception) {
                                        loginError = error.message ?: "Login failed. Check your details and try again."
                                    } finally { loginBusy = false }
                                }
                            }, colors = ButtonDefaults.buttonColors(containerColor = MahalaxmiRed)) { Text(if (loginBusy) "SIGNING IN…" else "LOGIN") }
                        },
                        dismissButton = null
                    )
                }
                LaunchedEffect(showStoreSwitchDialog, pendingSwitchChallenge) { if (showStoreSwitchDialog && pendingSwitchChallenge.isNotBlank()) { switchCountdown = 30; while (switchCountdown > 0) { delay(1000L); switchCountdown -= 1 } } }
                if (showStoreSwitchDialog) AlertDialog(onDismissRequest = { }, title = { Text("Confirm Store Change", color = MahalaxmiRed, fontWeight = FontWeight.Bold) }, text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { Text("This device is already registered to another store."); Text("CURRENT STORE: $pendingSwitchFromStore"); Text("DEVICE ID: $pendingSwitchFromDevice"); Text("NEW STORE: $pendingSwitchToStore"); Text(if (switchCountdown > 0) "Please wait $switchCountdown seconds before continuing." else "You can now continue to authorization.") } }, confirmButton = { Button(enabled = switchCountdown == 0, onClick = { showStoreSwitchDialog = false; storeSwitchPin = ""; showStoreSwitchPinDialog = true }, colors = ButtonDefaults.buttonColors(containerColor = MahalaxmiRed)) { Text("OK") } }, dismissButton = { TextButton(onClick = { val challenge = pendingSwitchChallenge; scope.launch { runCatching { storeAccessClient.cancelStoreSwitch(challenge) } }; pendingSwitchChallenge = ""; showStoreSwitchDialog = false; loginPassword = ""; showLoginDialog = true }) { Text("CANCEL") } })
                if (showStoreSwitchPinDialog) AlertDialog(onDismissRequest = { }, title = { Text("Authorization PIN", color = MahalaxmiRed, fontWeight = FontWeight.Bold) }, text = { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) { Text("Enter the authorization PIN to switch this device to $pendingSwitchToStore."); OutlinedTextField(value = storeSwitchPin, onValueChange = { storeSwitchPin = it.take(32) }, label = { Text("Authorization PIN") }, singleLine = true, visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), modifier = Modifier.fillMaxWidth()); if (loginError.isNotBlank()) Text(loginError, color = MahalaxmiRed, fontSize = 12.sp) } }, confirmButton = { Button(enabled = !loginBusy && storeSwitchPin.isNotBlank(), onClick = { scope.launch { loginBusy = true; loginError = ""; try { val session = storeAccessClient.confirmStoreSwitch(pendingSwitchChallenge, loginMobile, pendingSwitchToStore, storeSwitchPin); store = session.storeName; prefs.edit().putString("store", session.storeName).apply(); loginPassword = ""; storeSwitchPin = ""; pendingSwitchChallenge = ""; showStoreSwitchPinDialog = false; showLoginDialog = false; if (screen == AppScreen.Archive) archiveSyncMessage = "Signed in as ${session.storeName}. Tap SYNC to recover records." } catch (error: Exception) { loginError = error.message ?: "Store switch authorization failed." } finally { loginBusy = false } } }, colors = ButtonDefaults.buttonColors(containerColor = MahalaxmiRed)) { Text(if (loginBusy) "VERIFYING…" else "CONFIRM") } }, dismissButton = { TextButton(onClick = { val challenge = pendingSwitchChallenge; scope.launch { runCatching { storeAccessClient.cancelStoreSwitch(challenge) } }; pendingSwitchChallenge = ""; storeSwitchPin = ""; showStoreSwitchPinDialog = false; loginPassword = ""; loginError = ""; showLoginDialog = true }) { Text("CANCEL") } })
                if (showArchiveCategoryPicker) {
                    AlertDialog(onDismissRequest = { showArchiveCategoryPicker = false }, title = { Text("Filter categories") },
                        text = { Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                            archiveEntries.map { it.category.trim() }.filter { it.isNotBlank() }.distinct().sorted().forEach { cat ->
                                Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                    Checkbox(checked = cat in archiveCategorySelection, onCheckedChange = { checked -> archiveCategorySelection = if (checked) archiveCategorySelection + cat else archiveCategorySelection - cat })
                                    Text(cat, fontSize = 13.sp)
                                }
                            }
                        } },
                        confirmButton = { TextButton(onClick = { showArchiveCategoryPicker = false }) { Text("APPLY", color = MahalaxmiRed) } },
                        dismissButton = { TextButton(onClick = { archiveCategorySelection = emptySet(); showArchiveCategoryPicker = false }) { Text("CLEAR") } })
                }
                if (updateDialogOpen) {
                    val availableUpdate = updateInfo
                    AlertDialog(
                        onDismissRequest = { },
                        title = {
                            Text(
                                if (availableUpdate == null) "Update required"
                                else "Update required • ${availableUpdate.versionName}"
                            )
                        },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    when {
                                        updateDownloading -> "Downloading update… Please wait."
                                        downloadedUpdateApk != null -> "Download complete. Install the update to continue."
                                        else -> "A new version is available. Update the app to continue using MahaMart Expiry Manager."
                                    }
                                )
                                if (updateDownloading) {
                                    LinearProgressIndicator(
                                        progress = { updateProgress / 100f },
                                        modifier = Modifier.fillMaxWidth(),
                                        color = MahalaxmiRed
                                    )
                                    Text("$updateProgress% downloaded", fontSize = 12.sp)
                                }
                                if (updateStatus.isNotBlank()) {
                                    Text(updateStatus, fontSize = 12.sp, color = Color.Gray)
                                }
                            }
                        },
                        confirmButton = {
                            if (availableUpdate != null && downloadedUpdateApk == null) {
                                Button(
                                    enabled = !updateDownloading,
                                    onClick = {
                                        scope.launch {
                                            updateDownloading = true
                                            updateStatus = "Preparing download…"
                                            updateProgress = 0
                                            try {
                                                downloadedUpdateApk = AppUpdateManager.download(availableUpdate, applicationContext) {
                                                    updateProgress = it
                                                }
                                                updateStatus = "APK downloaded successfully."
                                            } catch (error: Exception) {
                                                updateStatus = error.message ?: "Download failed. Tap UPDATE to retry."
                                            } finally {
                                                updateDownloading = false
                                            }
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = MahalaxmiRed)
                                ) {
                                    Text(if (updateDownloading) "DOWNLOADING…" else "UPDATE")
                                }
                            } else if (downloadedUpdateApk != null) {
                                Button(
                                    onClick = {
                                        if (AppUpdateManager.canInstallPackages(this@MainActivity)) {
                                            runCatching {
                                                AppUpdateManager.install(this@MainActivity, downloadedUpdateApk!!)
                                            }.onFailure {
                                                updateStatus = it.message ?: "Could not open Android installer."
                                            }
                                        } else {
                                            updateStatus = "Allow installation for MahaMart Expiry Manager, then return and tap INSTALL UPDATE."
                                            AppUpdateManager.openInstallPermissionSettings(this@MainActivity)
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = MahalaxmiRed)
                                ) {
                                    Text("INSTALL UPDATE")
                                }
                            }
                        },
                        dismissButton = null
                    )
                }
                if (showNoExpiryConfirmDialog) {
                    val alreadyMarked = currentSessionEntries.filter { it.expiry.equals("NO EXPIRY", true) }
                        .map { it.noExpiryCategory }.filter { it.isNotBlank() }.distinctBy { it.uppercase() }
                    AlertDialog(
                        onDismissRequest = { showNoExpiryConfirmDialog = false; pendingNoExpiryCategory = "" },
                        title = { Text("Confirm NO EXPIRY") },
                        text = {
                            val previous = if (alreadyMarked.isEmpty()) "" else "Already marked NO EXPIRY for: ${alreadyMarked.joinToString(", ")}.\n\n"
                            Text(previous + "Are you sure you want to save NO EXPIRY for $pendingNoExpiryCategory for the present business day?")
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                val chosen = pendingNoExpiryCategory
                                showNoExpiryConfirmDialog = false
                                pendingNoExpiryCategory = ""
                                if (chosen.isNotBlank()) saveNoExpiryEntry(chosen)
                            }) { Text("YES, SAVE", color = MahalaxmiRed) }
                        },
                        dismissButton = { TextButton(onClick = { showNoExpiryConfirmDialog = false; pendingNoExpiryCategory = "" }) { Text("CANCEL") } }
                    )
                }
                if (showNoExpiryAlreadyDialog) {
                    val marked = currentSessionEntries.filter { it.expiry.equals("NO EXPIRY", true) }
                        .map { it.noExpiryCategory }.filter { it.isNotBlank() }.distinctBy { it.uppercase() }
                    AlertDialog(
                        onDismissRequest = { showNoExpiryAlreadyDialog = false },
                        title = { Text("NO EXPIRY already marked") },
                        text = { Text("Already marked NO EXPIRY for: ${marked.joinToString(", ")}.") },
                        confirmButton = { TextButton(onClick = { showNoExpiryAlreadyDialog = false }) { Text("OK", color = MahalaxmiRed) } }
                    )
                }
                if (categoryMismatchPending) {
                    val todayCategories = scheduledSupabaseCategories
                    AlertDialog(
                        onDismissRequest = { categoryMismatchPending = false },
                        title = { Text("Category mismatch") },
                        text = {
                            Text(
                                "Product: $name\nEntered SKU category: ${category.ifBlank { "Unknown" }}\nPresent day category: ${todayCategories.joinToString(", ").ifBlank { "None scheduled" }}\n\nDo you wish to continue?"
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                categoryMismatchPending = false
                                saveExpiryEntry()
                            }) { Text("YES", color = MahalaxmiRed) }
                        },
                        dismissButton = {
                            TextButton(onClick = { categoryMismatchPending = false }) { Text("NO") }
                        }
                    )
                }
                if (selectedHistoryEntry != null) {
                    val item = selectedHistoryEntry!!
                    val loggedAt = runCatching {
                        java.time.OffsetDateTime.parse(item.createdAt)
                            .atZoneSameInstant(IndiaZone)
                            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                    }.getOrDefault(item.createdAt)
                    val historyDetailSheetState = rememberModalBottomSheetState(
                        skipPartiallyExpanded = true
                    )
                    ModalBottomSheet(
                        onDismissRequest = { selectedHistoryEntry = null },
                        sheetState = historyDetailSheetState,
                        containerColor = Color.White,
                        shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp),
                        dragHandle = null
                    ) {
                        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
                            Row(
                                Modifier.fillMaxWidth().padding(start = 22.dp, end = 16.dp, top = 22.dp, bottom = 18.dp),
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                        Text(item.category.ifBlank { item.noExpiryCategory.ifBlank { "LOOSE ITEMS" } }.uppercase(), color = MahalaxmiRed, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                                        Text("  ·  ", color = Color.Gray)
                                        Text(if (item.syncStatus == "SYNCED") "Synced" else "Pending Sync", color = if (item.syncStatus == "SYNCED") Color(0xFF2E7D32) else Color(0xFF9A5B00), fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                    }
                                    Text(item.productName.ifBlank { "NO EXPIRY FOUND" }, color = Color(0xFF111827), fontSize = 23.sp, fontWeight = FontWeight.Bold)
                                }
                                IconButton(onClick = { selectedHistoryEntry = null }) {
                                    Text("×", color = Color(0xFF334155), fontSize = 30.sp)
                                }
                            }
                            HorizontalDivider(color = Color(0xFFE5E7EB))
                            @Composable
                            fun DetailCell(label: String, value: String, modifier: Modifier) {
                                Column(
                                    modifier.background(Color(0xFFF7F8FA), RoundedCornerShape(16.dp)).padding(horizontal = 14.dp, vertical = 15.dp),
                                    verticalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Text(label, color = Color(0xFF64748B), fontSize = 12.sp, fontWeight = FontWeight.Medium)
                                    Text(value.ifBlank { "—" }, color = Color(0xFF111827), fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    DetailCell("Branch", item.store, Modifier.weight(1f))
                                    DetailCell("Logged Date & Time", loggedAt, Modifier.weight(1f))
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    DetailCell("Quantity", item.quantity.toString(), Modifier.weight(1f))
                                    DetailCell("Expiry Date", if (item.expiry.equals("NO EXPIRY", true)) "NO EXPIRY" else item.expiryDate, Modifier.weight(1f))
                                }
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    DetailCell("SKU Code", item.skuCode, Modifier.weight(1f))
                                    DetailCell("EAN / Scanned", item.scannedCode, Modifier.weight(1f))
                                }
                            }
                            HorizontalDivider(color = Color(0xFFE5E7EB))
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 16.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                OutlinedButton(
                                    onClick = { selectedHistoryEntry = null },
                                    modifier = Modifier.weight(1f).height(54.dp),
                                    shape = RoundedCornerShape(14.dp)
                                ) { Text("CLOSE", fontWeight = FontWeight.Bold) }
                                Button(
                                    onClick = {
                                        pendingDelete = item
                                        selectedHistoryEntry = null
                                    },
                                    modifier = Modifier.weight(1f).height(54.dp),
                                    shape = RoundedCornerShape(14.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFFFE4E4), contentColor = MahalaxmiRed)
                                ) { Text("DELETE", fontWeight = FontWeight.Bold) }
                            }
                        }
                    }
                }

                if (pendingDelete != null) {
                    AlertDialog(
                        onDismissRequest = { pendingDelete = null },
                        title = { Text("Confirm deletion") },
                        text = { Text("Delete this expiry entry from the active history? It will be marked deleted and queued for sync.") },
                        confirmButton = {
                            TextButton(onClick = {
                                val item = pendingDelete
                                pendingDelete = null
                                if (item != null) {
                                    deleteEntryFeedback()
                                    scope.launch {
                                    dao.softDeleteEntry(item.id, LocalDateTime.now(IndiaZone).atZone(IndiaZone).toOffsetDateTime().toString())
                                    }
                                }
                            }) { Text("DELETE", color = MahalaxmiRed) }
                        },
                        dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("CANCEL") } }
                    )
                }
                BackHandler(enabled = true) {
                    showExitDialog = true
                }

                if (showExitDialog) {
                    AlertDialog(
                        onDismissRequest = { showExitDialog = false },
                        title = { Text("Exit MahaMart Expiry Manager", fontWeight = FontWeight.Bold) },
                        text = { Text("Are you sure you want to exit the app? Any saved local entries will remain safe.") },
                        confirmButton = {
                            TextButton(onClick = {
                                showExitDialog = false
                                this@MainActivity.finish()
                            }) {
                                Text("EXIT", color = MahalaxmiRed, fontWeight = FontWeight.Bold)
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { showExitDialog = false }) {
                                Text("CANCEL")
                            }
                        },
                        containerColor = Color.White,
                        shape = RoundedCornerShape(20.dp)
                    )
                }

                Scaffold(
                    bottomBar = {
                        NavigationBar(containerColor = Color.White) {
                            NavigationBarItem(
                                selected = screen == AppScreen.Scan,
                                onClick = { screen = AppScreen.Scan },
                                icon = { Text("▣", fontSize = 20.sp) },
                                label = { Text("Scan") }
                            )
                            NavigationBarItem(
                                selected = screen == AppScreen.Lookup,
                                onClick = { screen = AppScreen.Lookup },
                                icon = { Text("⌕", fontSize = 20.sp) },
                                label = { Text("SKU Lookup") }
                            )
                            NavigationBarItem(
                                selected = screen == AppScreen.History,
                                onClick = { screen = AppScreen.History },
                                icon = { Text("☷", fontSize = 20.sp) },
                                label = { Text("History") }
                            )
                            NavigationBarItem(
                                selected = screen == AppScreen.Settings,
                                onClick = { screen = AppScreen.Settings },
                                icon = { Text("⚙", fontSize = 20.sp) },
                                label = { Text("Settings") }
                            )
                        }
                    }
                ) { padding ->
                    Column(
                        Modifier.fillMaxSize().padding(padding).background(Color(0xFFF7F7F7))
                    ) {
                        Column(
                            Modifier.fillMaxWidth()
                                .background(Color.White)
                                .padding(horizontal = 16.dp, vertical = 6.dp)
                        ) {
                            Text(
                                "MAHALAXMI MAHAMART",
                                color = MahalaxmiRed,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.sp
                            )
                            Text(
                                "Expiry Manager",
                                color = Color(0xFF25282C),
                                fontSize = 25.sp,
                                lineHeight = 29.sp,
                                fontWeight = FontWeight.ExtraBold
                            )
                        }
                        Divider(color = Color(0xFFE5E7EB), thickness = 1.dp)

                        when (screen) {
                            AppScreen.Scan -> {
                                Column(
                                    Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 4.dp).verticalScroll(rememberScrollState()),
                                    verticalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Row(
                                        Modifier.fillMaxWidth().height(40.dp).padding(top = 1.dp),
                                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                                    ) {
                                        Row(
                                            modifier = Modifier.weight(1f).fillMaxHeight()
                                                .horizontalScroll(rememberScrollState()),
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                                        ) {
                                            if (todaySchedule.isEmpty()) {
                                                Text(
                                                    "No categories scheduled today",
                                                    fontSize = 12.sp,
                                                    color = Color(0xFF73777D),
                                                    maxLines = 1
                                                )
                                            } else {
                                                todaySchedule.forEach { row ->
                                                    Surface(
                                                        shape = RoundedCornerShape(18.dp),
                                                        color = Color(0xFFFCEBEC)
                                                    ) {
                                                        Text(
                                                            row.baseCategory,
                                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                                            fontSize = 12.sp,
                                                            lineHeight = 16.sp,
                                                            fontWeight = FontWeight.Bold,
                                                            color = MahalaxmiRed,
                                                            maxLines = 1,
                                                            softWrap = false
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                        TextButton(
                                            onClick = {
                                                showReturnRules = true
                                                if (returnRules.isEmpty() && !returnRulesLoading) {
                                                    scope.launch {
                                                        returnRulesLoading = true
                                                        returnRulesError = ""
                                                        try {
                                                            returnRules = syncRepository.fetchReturnRules()
                                                        } catch (error: Exception) {
                                                            returnRulesError = error.message ?: "Could not load return rules."
                                                        } finally {
                                                            returnRulesLoading = false
                                                        }
                                                    }
                                                }
                                            },
                                            modifier = Modifier.height(36.dp),
                                            contentPadding = PaddingValues(horizontal = 5.dp, vertical = 0.dp)
                                        ) { Text("ⓘ Rules", fontSize = 11.sp, color = MahalaxmiRed, fontWeight = FontWeight.Bold, maxLines = 1) }
                                    }
                                    if (showReturnRules) {
                                        val categoryRules = todaySchedule.flatMap { row ->
                                            scheduleMasterCategoryKeys(row)
                                                .mapNotNull { scheduledCategory ->
                                                    val rule = categoryRuleFor(scheduledCategory, returnRules)
                                                    rule?.let {
                                                        val effective = maxOf(it.returnDays, row.cycleDays)
                                                        Triple(it.matchValue, it, effective)
                                                    }
                                                }
                                                .distinctBy { normalizedRuleName(it.first) }
                                        }
                                        val brandRules = returnRules.filter { it.ruleType == "brand" }
                                            .sortedByDescending { it.priority }
                                        AlertDialog(
                                            onDismissRequest = { showReturnRules = false },
                                            title = { Text("Return Rules • ${LocalDate.now(IndiaZone)}") },
                                            text = {
                                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    Text("TODAY'S SCHEDULED CATEGORIES", fontWeight = FontWeight.Bold, color = MahalaxmiRed)
                                                    when {
                                                        returnRulesLoading -> Text("Loading rules from Supabase…")
                                                        returnRulesError.isNotBlank() -> Text("Could not load rules: $returnRulesError")
                                                        todaySchedule.isEmpty() -> Text("No category is scheduled for today.")
                                                        categoryRules.isEmpty() -> Text("No matching category rules were found for today's schedule.")
                                                        else -> categoryRules.forEach { (categoryName, rule, effective) ->
                                                            Column {
                                                                Text(categoryName, fontWeight = FontWeight.SemiBold)
                                                                Text("Return days: ${effective} days", fontSize = 13.sp)
                                                                if (effective != rule.returnDays) {
                                                                    val scheduleCycle = todaySchedule.firstOrNull { row ->
                                                                        scheduleMasterCategoryKeys(row).any {
                                                                            normalizedRuleName(it) == normalizedRuleName(categoryName)
                                                                        }
                                                                    }?.cycleDays
                                                                    Text("Configured: ${rule.returnDays} days • Cycle: ${scheduleCycle ?: 0} days", fontSize = 11.sp, color = Color.Gray)
                                                                }
                                                            }
                                                        }
                                                    }
                                                    Divider()
                                                    Text("BRAND RULES", fontWeight = FontWeight.Bold, color = MahalaxmiRed)
                                                    if (returnRulesLoading) {
                                                        Text("Loading brand rules…")
                                                    } else if (brandRules.isEmpty()) {
                                                        Text("Himalaya — 60 days\nKellogg's — 30 days", fontSize = 13.sp)
                                                        Text("Live brand rules could not be confirmed; showing configured defaults.", fontSize = 11.sp, color = Color.Gray)
                                                    } else {
                                                        brandRules.forEach { rule ->
                                                            Text("${rule.matchValue}: ${rule.returnDays} days", fontWeight = FontWeight.SemiBold)
                                                        }
                                                    }
                                                }
                                            },
                                            confirmButton = { TextButton(onClick = { showReturnRules = false }) { Text("CLOSE") } }
                                        )
                                    }
                                    Card(
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(14.dp),
                                        colors = CardDefaults.cardColors(containerColor = Color(0xFFF0EAF6))
                                    ) {
                                        Column(Modifier.padding(horizontal = 12.dp, vertical = 7.dp)) {
                                            Text(
                                                "CURRENT STORE",
                                                color = Color(0xFF77717E),
                                                fontSize = 10.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                letterSpacing = 0.5.sp
                                            )
                                            Text(
                                                if (store.isBlank()) "Select store in Settings" else store,
                                                color = Color(0xFF29252F),
                                                fontSize = 15.sp,
                                                fontWeight = FontWeight.Bold
                                            )
                                        }
                                    }
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                                    ) {
                                        OutlinedTextField(
                                            value = code, onValueChange = { code = it },
                                            label = { Text("SKU code / scanned barcode") },
                                            modifier = Modifier.weight(1f), singleLine = true,
                                            shape = RoundedCornerShape(11.dp),
                                            colors = OutlinedTextFieldDefaults.colors(
                                                focusedBorderColor = MahalaxmiRed,
                                                unfocusedBorderColor = Color(0xFFD0D4D9),
                                                focusedLabelColor = MahalaxmiRed
                                            )
                                        )
                                        Button(
                                            onClick = {
                                                GmsBarcodeScanning.getClient(this@MainActivity)
                                                    .startScan()
                                                    .addOnSuccessListener { barcode ->
                                                        barcode.rawValue?.let { scannedValue = it }
                                                    }
                                                    .addOnCanceledListener { message = "Scan cancelled" }
                                                    .addOnFailureListener { e -> message = "Scanner error: ${e.localizedMessage ?: "Please try again"}" }
                                            },
                                            modifier = Modifier.size(width = 60.dp, height = 56.dp),
                                            contentPadding = PaddingValues(0.dp),
                                            colors = ButtonDefaults.buttonColors(containerColor = MahalaxmiRed)
                                        ) { Text("📷", fontSize = 24.sp) }
                                    }
                                    OutlinedTextField(
                                        value = name, onValueChange = { },
                                        label = { Text("Product name (auto-filled)") },
                                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                                        readOnly = true,
                                        shape = RoundedCornerShape(11.dp),
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedBorderColor = MahalaxmiRed,
                                            unfocusedBorderColor = Color(0xFFD0D4D9),
                                            focusedLabelColor = MahalaxmiRed
                                        )
                                    )
                                    OutlinedTextField(
                                        value = category, onValueChange = { },
                                        label = { Text("Category (from product master)") },
                                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                                        readOnly = true,
                                        shape = RoundedCornerShape(11.dp),
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedBorderColor = MahalaxmiRed,
                                            unfocusedBorderColor = Color(0xFFD0D4D9),
                                            focusedLabelColor = MahalaxmiRed
                                        )
                                    )
                                    OutlinedTextField(
                                        value = qty, onValueChange = { qty = it.filter(Char::isDigit) },
                                        label = { Text("Quantity") },
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        modifier = Modifier.fillMaxWidth(), singleLine = true,
                                        shape = RoundedCornerShape(11.dp),
                                        colors = OutlinedTextFieldDefaults.colors(
                                            focusedBorderColor = MahalaxmiRed,
                                            unfocusedBorderColor = Color(0xFFD0D4D9),
                                            focusedLabelColor = MahalaxmiRed
                                        )
                                    )
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                if (returnRules.isEmpty() && !returnRulesLoading) {
                                                    runCatching { returnRules = syncRepository.fetchReturnRules() }
                                                }
                                                val current = runCatching { LocalDate.parse(expiry) }.getOrDefault(LocalDate.now(IndiaZone))
                                                val picker = android.app.DatePickerDialog(
                                                    this@MainActivity,
                                                    { _, year, month, day ->
                                                        expiry = LocalDate.of(year, month + 1, day).format(DateTimeFormatter.ISO_DATE)
                                                    },
                                                    current.year, current.monthValue - 1, current.dayOfMonth
                                                )
                                                val rule = categoryRuleFor(category, returnRules)
                                                val scheduledRow = scheduleRowForMasterCategory(category, todaySchedule)
                                                if (rule != null || scheduledRow != null) {
                                                    val effectiveDays = maxOf(rule?.returnDays ?: 0, scheduledRow?.cycleDays ?: 0)
                                                    val maxAllowed = LocalDate.now(IndiaZone).plusDays(effectiveDays.toLong())
                                                    picker.datePicker.maxDate = maxAllowed.atStartOfDay(IndiaZone).toInstant().toEpochMilli()
                                                }
                                                picker.show()
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth().height(46.dp),
                                        shape = RoundedCornerShape(12.dp),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFF5D4A8A)),
                                        border = androidx.compose.foundation.BorderStroke(1.dp, Color(0xFFD2CBDD))
                                    ) { Text("Expiry date: $expiry  •  Choose date", fontWeight = FontWeight.SemiBold) }

                                    Button(
                                        onClick = {
                                            vibrateFeedback(70L)
                                            val enteredCategory = normalizedRuleName(category)
                                            val allowedToday = scheduledSupabaseCategories.map(::normalizedRuleName)
                                            if (enteredCategory.isNotBlank() && enteredCategory !in allowedToday) {
                                                categoryMismatchPending = true
                                            } else {
                                                saveExpiryEntry()
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth().height(52.dp),
                                        shape = RoundedCornerShape(16.dp),
                                        colors = ButtonDefaults.buttonColors(containerColor = MahalaxmiRed)
                                    ) { Text("SAVE ENTRY", fontWeight = FontWeight.Bold, letterSpacing = 0.4.sp) }
                                    if (message.isNotBlank()) Text(message, color = MahalaxmiRed, fontSize = 13.sp)
                                }
                            }

                            AppScreen.Lookup -> {
                                val uniqueCategoryProducts = remember(todayCategoryProducts) {
                                    todayCategoryProducts.distinctBy { it.skuName.trim().lowercase() }
                                }
                                val filteredCategoryProducts = remember(uniqueCategoryProducts, lookupQuery) {
                                    if (lookupQuery.isBlank()) uniqueCategoryProducts
                                    else uniqueCategoryProducts.filter { product ->
                                        product.skuName.contains(lookupQuery, ignoreCase = true) ||
                                            product.skuCode.contains(lookupQuery, ignoreCase = true) ||
                                            product.scanCode.contains(lookupQuery, ignoreCase = true)
                                    }
                                }
                                Column(
                                    Modifier.fillMaxSize().padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    scheduledSupabaseCategories.forEach { actualCategory ->
                                        Text(actualCategory, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                                    }
                                    OutlinedTextField(
                                        value = lookupQuery,
                                        onValueChange = { lookupQuery = it },
                                        label = { Text("SKU search") },
                                        modifier = Modifier.fillMaxWidth(),
                                        singleLine = true
                                    )
                                    if (filteredCategoryProducts.isEmpty()) {
                                        Text(
                                            if (todayCategoryProducts.isEmpty()) "No products in today's category."
                                            else "No matching products.",
                                            color = Color.Gray,
                                            fontSize = 13.sp
                                        )
                                    } else {
                                        LazyColumn(
                                            modifier = Modifier.fillMaxSize(),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            items(filteredCategoryProducts, key = { "category-${it.rowId}" }) { product ->
                                                Card(
                                                    Modifier.fillMaxWidth(),
                                                    shape = RoundedCornerShape(8.dp)
                                                ) {
                                                    Column(Modifier.padding(10.dp)) {
                                                        Text(product.skuName, fontWeight = FontWeight.SemiBold)
                                                        Text(product.skuCode, fontSize = 12.sp, color = Color.Gray)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            AppScreen.History -> {
                                val historyEntries = currentSessionEntries.filter {
                                    it.store.equals(store, ignoreCase = true)
                                }.sortedByDescending { it.createdAt }
                                val pendingLocalCount = historyEntries.count { it.syncStatus != "SYNCED" }
                                Column(Modifier.fillMaxSize().padding(16.dp)) {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                        Text("Entry History", fontSize = 22.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                        IconButton(onClick = { screen = AppScreen.Archive }) {
                                            Text("▤", fontSize = 27.sp, color = MahalaxmiRed)
                                        }
                                    }
                                    Text("${historyEntries.size} entries saved locally • ${historyEntries.size - pendingLocalCount} synced", color = Color.Gray, modifier = Modifier.padding(top = 4.dp))
                                    if (pendingLocalCount > 0) {
                                        Text("$pendingLocalCount local record(s) waiting for Supabase upload", color = Color(0xFFEF6C00), fontSize = 12.sp, modifier = Modifier.padding(top = 3.dp, bottom = 6.dp))
                                    } else {
                                        Spacer(Modifier.height(6.dp))
                                    }
                                    Button(onClick = { shareCsv(historyEntries) }, enabled = historyEntries.isNotEmpty(), modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = MahalaxmiRed)) { Text("EXPORT CSV / SHARE") }
                                    Button(
                                        onClick = {
                                            if (!isUploading) {
                                                scope.launch {
                                                    isUploading = true
                                                    uploadMessage = "Uploading pending expiry records to Supabase…"
                                                    try {
                                                        val result = syncRepository.uploadPendingEntries()
                                                        uploadMessage = result.message
                                                    } catch (error: Exception) {
                                                        uploadMessage = "Upload failed; records remain pending. ${error.message ?: "Check internet, table and permissions."}"
                                                    } finally {
                                                        isUploading = false
                                                    }
                                                }
                                            }
                                        },
                                        enabled = !isUploading && pendingLocalCount > 0,
                                        modifier = Modifier.fillMaxWidth(),
                                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF455A64))
                                    ) { Text(if (isUploading) "UPLOADING…" else "UPLOAD TO SUPABASE") }
                                    Text(uploadMessage, color = if (uploadMessage.startsWith("Upload failed")) MahalaxmiRed else Color.Gray, fontSize = 12.sp)
                                    if (historyEntries.isEmpty()) {
                                        Text("No entries saved for the current day yet.", color = Color.Gray, modifier = Modifier.padding(top = 8.dp))
                                    } else {
                                        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                            items(historyEntries, key = { it.id }) { item ->
                                                Card(
                                                    Modifier.fillMaxWidth().clickable { selectedHistoryEntry = item },
                                                    shape = RoundedCornerShape(12.dp)
                                                ) {
                                                    Column(Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 13.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                                                        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                                            Text(item.productName, fontWeight = FontWeight.Bold, fontSize = 15.sp, modifier = Modifier.weight(1f), maxLines = 1)
                                                            Text("SKU ${item.skuCode}", color = Color(0xFF475569), fontSize = 12.sp, maxLines = 1)
                                                            Spacer(Modifier.width(12.dp))
                                                            Text("Qty ${item.quantity}", fontWeight = FontWeight.Bold, fontSize = 14.sp, maxLines = 1)
                                                        }
                                                        Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                                            Text(item.category.ifBlank { "Uncategorised" }, color = Color(0xFF64748B), fontSize = 12.sp, modifier = Modifier.weight(1f), maxLines = 1)
                                                            Text(if (item.expiry == "NO EXPIRY") "NO EXPIRY" else item.expiryDate, color = Color(0xFF475569), fontSize = 12.sp)
                                                            Spacer(Modifier.width(10.dp))
                                                            val synced = item.syncStatus == "SYNCED"
                                                            Surface(color = if (synced) Color(0xFFE8F5E9) else Color(0xFFFFF3CD), shape = RoundedCornerShape(20.dp)) {
                                                                Text(if (synced) "SYNCED" else "PENDING", color = if (synced) Color(0xFF2E7D32) else Color(0xFF9A5B00), fontSize = 10.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp))
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            AppScreen.Archive -> {
                                // Live archive view is built from the local Room history first.
                                // Supabase archive rows are only an older-history cache; no network
                                // request is needed to show entries captured on this device.
                                val localArchiveRows = remember(entries) {
                                    entries.map { entry ->
                                        val localDateTime = runCatching {
                                            java.time.OffsetDateTime.parse(entry.createdAt).atZoneSameInstant(IndiaZone).toLocalDateTime()
                                        }.getOrNull()
                                        ArchiveEntryEntity(
                                            id = entry.id,
                                            location = entry.store,
                                            skuCode = entry.skuCode,
                                            skuName = entry.productName,
                                            scannedCode = entry.scannedCode,
                                            quantity = entry.quantity,
                                            expiryDate = entry.expiryDate,
                                            category = entry.category,
                                            date = com.mahalaxmi.expiry.data.archiveBusinessDate(entry.sessionStart, entry.createdAt),
                                            time = localDateTime?.toLocalTime()?.format(DateTimeFormatter.ofPattern("HH:mm:ss")) ?: "",
                                            createdAt = entry.createdAt,
                                            expiry = entry.expiry,
                                            noExpiryCategory = entry.noExpiryCategory,
                                            sessionStart = entry.sessionStart
                                        )
                                    }
                                }
                                val allArchiveRows = remember(localArchiveRows, archiveEntries) {
                                    // Recalculate cached server rows too, so archives downloaded by older
                                    // app versions immediately follow the 3 PM IST business-day rule.
                                    (archiveEntries.map { cached ->
                                        cached.copy(date = com.mahalaxmi.expiry.data.archiveBusinessDate(cached.sessionStart, cached.createdAt))
                                    } + localArchiveRows).associateBy { it.id }.values.toList()
                                }
                                val storeArchiveCount = allArchiveRows.count { it.location.equals(store, ignoreCase = true) }
                                val filteredArchive = remember(allArchiveRows, archiveSearch, archiveDate, archiveCategorySelection, store) {
                                    val tokens = archiveSearch.trim().lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
                                    allArchiveRows.filter { row ->
                                        row.location.equals(store, ignoreCase = true) &&
                                        (archiveDate.isBlank() || row.date == archiveDate) &&
                                        (archiveCategorySelection.isEmpty() || row.category in archiveCategorySelection) &&
                                        tokens.all { token -> listOf(row.skuName, row.skuCode, row.scannedCode, row.category, row.noExpiryCategory).any { it.contains(token, ignoreCase = true) } }
                                    }.sortedWith(compareByDescending<ArchiveEntryEntity> { it.date }.thenByDescending { it.time })
                                }
                                Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                        Text("Data Archive", fontSize = 21.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                        TextButton(onClick = { screen = AppScreen.History }) { Text("BACK") }
                                    }
                                    Text("$storeArchiveCount records available locally • newest first", color = Color.Gray, fontSize = 12.sp)
                                    if (!archiveDownloadCompleted && archiveEntries.none { it.location.equals(store, ignoreCase = true) }) {
                                        Button(onClick = {
                                            if (!storeAccessClient.hasSession()) showLoginDialog = true
                                            else if (!archiveSyncBusy) showArchiveSyncConfirm = true
                                        }, enabled = !archiveSyncBusy, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = MahalaxmiRed)) {
                                            Text(if (archiveSyncBusy) "DOWNLOADING OLDER RECORDS…" else "DOWNLOAD OLDER SERVER RECORDS (ONCE)")
                                        }
                                    }
                                    if (archiveSyncBusy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = MahalaxmiRed)
                                    Text(if (archiveSyncBusy) archiveSyncProgress else archiveSyncMessage, fontSize = 12.sp, color = Color.Gray)
                                    OutlinedTextField(value = archiveSearch, onValueChange = { archiveSearch = it }, label = { Text("Search product / SKU / barcode") }, modifier = Modifier.fillMaxWidth(), singleLine = true)
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(onClick = {
                                            val today = LocalDate.now(IndiaZone)
                                            val picker = android.app.DatePickerDialog(this@MainActivity, { _, year, month, day -> archiveDate = LocalDate.of(year, month + 1, day).toString() }, today.year, today.monthValue - 1, today.dayOfMonth)
                                            picker.datePicker.maxDate = today.atStartOfDay(IndiaZone).toInstant().toEpochMilli()
                                            picker.show()
                                        }, modifier = Modifier.weight(1f)) { Text(if (archiveDate.isBlank()) "ALL DATES" else archiveDate, maxLines = 1) }
                                        OutlinedButton(onClick = { showArchiveCategoryPicker = true }, modifier = Modifier.weight(1f)) { Text(if (archiveCategorySelection.isEmpty()) "ALL CATEGORIES" else "${archiveCategorySelection.size} CATEGORIES", maxLines = 1) }
                                    }
                                    if (archiveDate.isNotBlank() || archiveCategorySelection.isNotEmpty() || archiveSearch.isNotBlank()) TextButton(onClick = { archiveDate = ""; archiveCategorySelection = emptySet(); archiveSearch = "" }) { Text("CLEAR FILTERS") }
                                    if (filteredArchive.isEmpty()) {
                                        Text("No matching records stored locally for these filters.", color = Color.Gray, fontSize = 13.sp)
                                    } else {
                                        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                            items(filteredArchive, key = { it.id }) { item ->
                                                Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(10.dp)) {
                                                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                                        Text(if (item.expiry.equals("NO EXPIRY", true)) "NO EXPIRY FOUND • ${item.noExpiryCategory}" else item.skuName.ifBlank { "(No product name)" }, fontWeight = FontWeight.Bold)
                                                        if (!item.expiry.equals("NO EXPIRY", true)) Text("SKU: ${item.skuCode}  •  Scanned: ${item.scannedCode}", fontSize = 12.sp)
                                                        Text("${item.location}  •  ${item.category}", fontSize = 12.sp, color = Color.Gray)
                                                        Text("Qty: ${item.quantity}  •  Expiry: ${if (item.expiry.equals("NO EXPIRY", true)) "—" else item.expiryDate}", fontSize = 12.sp)
                                                        Text("${item.date}  •  ${item.time}", fontSize = 11.sp, color = Color.Gray)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            AppScreen.Settings -> {
                                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                                    Text("Settings", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                                    Text("Product master import and local data", color = Color.Gray, modifier = Modifier.padding(top = 4.dp, bottom = 12.dp))
                                    val signedInDeviceId = prefs.getString("store_device_id", "").orEmpty()
                                    Text(
                                        "SIGNED IN STORE: $store ($signedInDeviceId)",
                                        fontSize = 13.sp,
                                        color = Color.Gray,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState())
                                            .padding(bottom = 8.dp)
                                    )
                                    Button(onClick = {
                                        if (store.isBlank()) {
                                            message = "Please select your store first."
                                        } else {
                                            val marked = currentSessionEntries.filter { it.expiry.equals("NO EXPIRY", true) }
                                                .map { it.noExpiryCategory }.filter { it.isNotBlank() }.distinctBy { it.uppercase() }
                                            val remaining = scheduledSupabaseCategories.filter { candidate ->
                                                marked.none { it.equals(candidate, ignoreCase = true) }
                                            }
                                            when {
                                                scheduledSupabaseCategories.isEmpty() -> message = "No matching Supabase categories found for today's scheduled categories. Sync the product master and try again."
                                                marked.size >= scheduledSupabaseCategories.size && marked.isNotEmpty() -> showNoExpiryAlreadyDialog = true
                                                remaining.isEmpty() -> showNoExpiryAlreadyDialog = true
                                                remaining.size == 1 -> {
                                                    pendingNoExpiryCategory = remaining.first()
                                                    showNoExpiryConfirmDialog = true
                                                }
                                                else -> {
                                                    selectedNoExpiryCategory = remaining.first()
                                                    showNoExpiryCategoryDialog = true
                                                }
                                            }
                                        }
                                    }, modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp), colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E7D32))) { Text("NO EXPIRY FOUND", fontWeight = FontWeight.Bold) }
                                    if (showNoExpiryCategoryDialog) {
                                        val marked = currentSessionEntries.filter { it.expiry.equals("NO EXPIRY", true) }
                                            .map { it.noExpiryCategory }.filter { it.isNotBlank() }.distinctBy { it.uppercase() }
                                        val options = scheduledSupabaseCategories.filter { candidate ->
                                            marked.none { it.equals(candidate, ignoreCase = true) }
                                        }
                                        AlertDialog(
                                            onDismissRequest = { showNoExpiryCategoryDialog = false },
                                            title = { Text("Which category has no expiry?") },
                                            text = {
                                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    options.forEach { option ->
                                                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                                                            RadioButton(selected = selectedNoExpiryCategory == option, onClick = { selectedNoExpiryCategory = option })
                                                            Text(option, modifier = Modifier.padding(start = 8.dp, top = 12.dp))
                                                        }
                                                    }
                                                }
                                            },
                                            confirmButton = {
                                                TextButton(onClick = {
                                                    val chosen = selectedNoExpiryCategory
                                                    showNoExpiryCategoryDialog = false
                                                    if (chosen.isNotBlank()) {
                                                        pendingNoExpiryCategory = chosen
                                                        showNoExpiryConfirmDialog = true
                                                    }
                                                }) { Text("CONTINUE") }
                                            },
                                            dismissButton = {
                                                TextButton(onClick = { showNoExpiryCategoryDialog = false }) { Text("CANCEL") }
                                            }
                                        )
                                    }
                                    if (message.isNotBlank()) Text(message, color = MahalaxmiRed, fontSize = 12.sp)
                                    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Text("SUPABASE SYNC", fontWeight = FontWeight.Bold, color = MahalaxmiRed)
                                            Surface(
                                                color = Color(0xFFFFF3F3),
                                                shape = RoundedCornerShape(8.dp),
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Text(
                                                    lastMasterSyncLabel,
                                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 9.dp),
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = MahalaxmiRed
                                                )
                                            }
                                            Text(syncMessage, fontSize = 12.sp, color = Color.Gray)
                                            if (isSyncing || syncTotal > 0) {
                                                val progress = if (syncTotal > 0) (syncCompleted.toFloat() / syncTotal.toFloat()).coerceIn(0f, 1f) else 0f
                                                LinearProgressIndicator(
                                                    progress = { progress },
                                                    modifier = Modifier.fillMaxWidth(),
                                                    color = MahalaxmiRed
                                                )
                                                Text(
                                                    if (syncTotal > 0) "$syncPhase: ${syncCompleted.coerceAtMost(syncTotal)} / $syncTotal rows  •  ${(progress * 100).toInt()}%"
                                                    else syncPhase,
                                                    fontSize = 12.sp,
                                                    color = Color.Gray
                                                )
                                            }
                                            Button(
                                                onClick = {
                                                    if (!isSyncing) {
                                                        scope.launch {
                                                            isSyncing = true
                                                            syncCompleted = 0
                                                            syncTotal = 0
                                                            syncPhase = "Connecting to Supabase…"
                                                            syncMessage = "Importing product master… expiry entries stay on this device."
                                                            try {
                                                                val result = syncRepository.sync { progress ->
                                                                    syncCompleted = progress.completed
                                                                    syncTotal = progress.total
                                                                    syncPhase = progress.phase
                                                                }
                                                                syncMessage = result.message
                                                                val completedAt = LocalDateTime.now(IndiaZone)
                                                                val completedAtValue = completedAt.toString()
                                                                prefs.edit().putString("master_last_sync", completedAtValue).apply()
                                                                lastMasterSync = completedAtValue
                                                                syncPhase = "Complete"
                                                                syncCompleted = result.productsUpdated
                                                                syncTotal = result.productsUpdated
                                                            } catch (error: Exception) {
                                                                syncMessage = error.message ?: "Sync failed. Check internet and Supabase configuration."
                                                                syncPhase = "Sync failed"
                                                            } finally {
                                                                isSyncing = false
                                                            }
                                                        }
                                                    }
                                                },
                                                enabled = !isSyncing && !syncCooldownActive,
                                                modifier = Modifier.fillMaxWidth(),
                                                colors = ButtonDefaults.buttonColors(containerColor = MahalaxmiRed)
                                            ) {
                                                Text(when {
                                                    isSyncing -> "SYNCING…"
                                                    syncCooldownActive -> "SYNC LOCKED"
                                                    else -> "SYNC NOW"
                                                })
                                            }
                                            if (syncCooldownActive) {
                                                Text(syncCooldownLabel, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.Gray)
                                            }
                                        }
                                    }
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                updateChecking = true
                                                updateStatus = "Checking GitHub for the latest release…"
                                                updateInfo = null
                                                downloadedUpdateApk = null
                                                updateDialogOpen = false
                                                try {
                                                    updateInfo = AppUpdateManager.checkForUpdate()
                                                    if (updateInfo != null) {
                                                        updateStatus = "Version ${updateInfo!!.versionName} is available."
                                                        updateDialogOpen = true
                                                    } else {
                                                        Toast.makeText(this@MainActivity, "This app is already up to date.", Toast.LENGTH_SHORT).show()
                                                    }
                                                } catch (error: Exception) {
                                                    Toast.makeText(
                                                        this@MainActivity,
                                                        error.message ?: "Could not check for updates.",
                                                        Toast.LENGTH_LONG
                                                    ).show()
                                                } finally {
                                                    updateChecking = false
                                                }
                                            }
                                        },
                                        enabled = !updateChecking,
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Text(if (updateChecking) "CHECKING FOR UPDATES…" else "CHECK FOR APP UPDATES")
                                    }
                                    Text("Current Version: ${BuildConfig.VERSION_NAME}", fontSize = 12.sp, color = Color.Gray, modifier = Modifier.padding(top = 4.dp, bottom = 8.dp))
                                    OutlinedTextField(
                                        value = store,
                                        onValueChange = {},
                                        readOnly = true,
                                        label = { Text("Store name") },
                                        modifier = Modifier.fillMaxWidth(),
                                        singleLine = true
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
