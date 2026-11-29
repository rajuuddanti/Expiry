package com.mahalaxmi.expiry.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/** Return the 3 PM IST business date for an archive row. */
fun archiveBusinessDate(sessionStart: String, createdAt: String): String {
    val indiaZone = java.time.ZoneId.of("Asia/Kolkata")
    val sessionDate = runCatching {
        java.time.OffsetDateTime.parse(sessionStart).atZoneSameInstant(indiaZone).toLocalDate()
    }.getOrNull()
    if (sessionDate != null) return sessionDate.toString()

    return runCatching {
        val created = java.time.OffsetDateTime.parse(createdAt).atZoneSameInstant(indiaZone).toLocalDateTime()
        (if (created.hour < 15) created.toLocalDate().minusDays(1) else created.toLocalDate()).toString()
    }.getOrElse { createdAt.take(10) }
}

/** Server archive cache. Separate from active Expiry Manager history and never uploaded. */
@Entity(
    tableName = "archive_entries",
    indices = [
        Index(value = ["date"]),
        Index(value = ["category"]),
        Index(value = ["location", "date"])
    ]
)
data class ArchiveEntryEntity(
    @PrimaryKey val id: String,
    val location: String,
    val skuCode: String,
    val skuName: String,
    val scannedCode: String,
    val quantity: Int,
    val expiryDate: String,
    val category: String,
    val date: String,
    val time: String,
    val createdAt: String,
    val expiry: String,
    val noExpiryCategory: String,
    val sessionStart: String
)
