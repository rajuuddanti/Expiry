package com.mahalaxmi.expiry.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface ExpiryDao {
    @Query("SELECT * FROM expiry_entries WHERE deletedAt IS NULL ORDER BY createdAt DESC")
    fun observeEntries(): Flow<List<ExpiryEntryEntity>>
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertEntry(entry: ExpiryEntryEntity)
    @Query("UPDATE expiry_entries SET deletedAt = :deletedAt, syncStatus = 'PENDING', uploadClaimId = NULL WHERE id = :id AND deletedAt IS NULL")
    suspend fun softDeleteEntry(id: String, deletedAt: String)
    @Query("SELECT id FROM expiry_entries WHERE syncStatus = 'PENDING' ORDER BY createdAt ASC LIMIT 100")
    suspend fun getPendingEntryIds(): List<String>

    @Query("SELECT COUNT(*) FROM expiry_entries WHERE syncStatus = 'UPLOADING'")
    suspend fun activeUploadClaimCount(): Int

    @Query("UPDATE expiry_entries SET syncStatus = 'PENDING', uploadClaimId = NULL WHERE syncStatus = 'UPLOADING' AND lastSyncAttemptAt < :staleBefore")
    suspend fun releaseStaleUploadClaims(staleBefore: String)

    @Query("UPDATE expiry_entries SET syncStatus = 'UPLOADING', uploadClaimId = :claimId, lastSyncAttemptAt = :attemptedAt, lastSyncError = NULL WHERE id IN (:ids) AND syncStatus = 'PENDING'")
    suspend fun assignUploadClaim(ids: List<String>, claimId: String, attemptedAt: String)

    @Query("SELECT * FROM expiry_entries WHERE uploadClaimId = :claimId ORDER BY createdAt ASC")
    suspend fun getEntriesForUploadClaim(claimId: String): List<ExpiryEntryEntity>

    @Transaction
    suspend fun claimNextUploadBatch(claimId: String, attemptedAt: String, staleBefore: String): List<ExpiryEntryEntity> {
        releaseStaleUploadClaims(staleBefore)
        if (activeUploadClaimCount() > 0) return emptyList()
        val ids = getPendingEntryIds()
        if (ids.isEmpty()) return emptyList()
        assignUploadClaim(ids, claimId, attemptedAt)
        return getEntriesForUploadClaim(claimId)
    }

    @Query("UPDATE expiry_entries SET syncStatus = 'SYNCED', uploadClaimId = NULL, lastSyncError = NULL WHERE uploadClaimId = :claimId")
    suspend fun markUploadClaimSynced(claimId: String)

    @Query("UPDATE expiry_entries SET syncStatus = 'PENDING', uploadClaimId = NULL, lastSyncError = :error, lastSyncAttemptAt = :attemptedAt WHERE uploadClaimId = :claimId")
    suspend fun releaseUploadClaimAfterFailure(claimId: String, error: String, attemptedAt: String)
    @Query("""
        SELECT COUNT(*) FROM expiry_entries
        WHERE store = :store AND sessionStart = :sessionStart
          AND UPPER(TRIM(expiry)) = 'NO EXPIRY'
          AND UPPER(TRIM(noExpiryCategory)) = UPPER(TRIM(:category))
          AND deletedAt IS NULL
    """)
    suspend fun activeNoExpiryCount(store: String, sessionStart: String, category: String): Int
    @Query("""
        SELECT * FROM product_master
        WHERE isActive = 1 AND (
            UPPER(TRIM(scanCode)) = UPPER(TRIM(:code))
            OR (TRIM(scanCode) <> '' AND TRIM(:code) <> ''
                AND TRIM(scanCode) NOT GLOB '*[^0-9]*' AND TRIM(:code) NOT GLOB '*[^0-9]*'
                AND LTRIM(TRIM(scanCode), '0') = LTRIM(TRIM(:code), '0'))
        )
        ORDER BY rowOrder ASC LIMIT 1
    """)
    suspend fun findProductByScanCode(code: String): ProductMasterEntity?
    @Query("""
        SELECT * FROM product_master
        WHERE isActive = 1 AND (
            UPPER(TRIM(skuCode)) = UPPER(TRIM(:code))
            OR (TRIM(skuCode) <> '' AND TRIM(:code) <> ''
                AND TRIM(skuCode) NOT GLOB '*[^0-9]*' AND TRIM(:code) NOT GLOB '*[^0-9]*'
                AND LTRIM(TRIM(skuCode), '0') = LTRIM(TRIM(:code), '0'))
        )
        ORDER BY rowOrder ASC LIMIT 1
    """)
    suspend fun findProductBySku(code: String): ProductMasterEntity?
    /** FCFS reverse lookup: first matching name row in master source order. */
    @Query("SELECT * FROM product_master WHERE LOWER(TRIM(skuName)) = LOWER(TRIM(:name)) AND isActive = 1 ORDER BY rowOrder ASC LIMIT 1")
    suspend fun findFirstProductByName(name: String): ProductMasterEntity?
    @Query("SELECT * FROM product_master WHERE isActive = 1 AND (LOWER(skuName) LIKE '%' || LOWER(:query) || '%' OR scanCode LIKE '%' || :query || '%') ORDER BY rowOrder ASC LIMIT 100")
    suspend fun searchProducts(query: String): List<ProductMasterEntity>
    @Query("SELECT * FROM product_master WHERE isActive = 1 AND UPPER(TRIM(COALESCE(category, ''))) IN (:categories) ORDER BY rowOrder ASC")
    suspend fun getProductsForCategories(categories: List<String>): List<ProductMasterEntity>
    @Query("SELECT COUNT(*) FROM product_master WHERE isActive = 1")
    suspend fun activeProductCount(): Int
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertProducts(products: List<ProductMasterEntity>)
    @Query("DELETE FROM product_master")
    suspend fun clearProductMaster()
    /** Replace cached master only; retain every row and never touch expiry history. */
    @Transaction
    suspend fun replaceProductMaster(products: List<ProductMasterEntity>) {
        require(products.isNotEmpty()) { "Refusing to replace product master with an empty result." }
        clearProductMaster()
        products.chunked(400).forEach { upsertProducts(it) }
    }
    @Query("UPDATE expiry_entries SET lastSyncAttemptAt = :attemptedAt, lastSyncError = NULL WHERE id IN (:ids)")
    suspend fun markSyncAttempt(ids: List<String>, attemptedAt: String)

    @Query("UPDATE expiry_entries SET lastSyncAttemptAt = :attemptedAt, lastSyncError = :error WHERE id IN (:ids)")
    suspend fun markSyncFailed(ids: List<String>, error: String, attemptedAt: String)

    @Query("UPDATE expiry_entries SET syncStatus = 'SYNCED', lastSyncError = NULL WHERE id IN (:ids)")
    suspend fun markEntriesSynced(ids: List<String>)

    /** Archive rows are server-sourced snapshots; conflict-ignore preserves the first local copy. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertArchiveEntries(entries: List<ArchiveEntryEntity>): List<Long>

    @Query("SELECT * FROM archive_entries ORDER BY date DESC, time DESC, id DESC")
    fun observeArchiveEntries(): Flow<List<ArchiveEntryEntity>>

    @Query("SELECT COUNT(*) FROM archive_entries")
    suspend fun archiveEntryCount(): Int

    @Query("DELETE FROM archive_entries WHERE date < :cutoffDate")
    suspend fun pruneArchiveBefore(cutoffDate: String)

    @Query("SELECT id FROM archive_entries")
    suspend fun getArchiveIds(): List<String>

    @Query("SELECT DISTINCT category FROM archive_entries WHERE category <> '' ORDER BY category COLLATE NOCASE")
    suspend fun getArchiveCategories(): List<String>
}
