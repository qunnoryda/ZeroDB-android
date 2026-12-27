package app.zerodb.player

import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(primaryKeys = ["owner", "key"])
data class SyncPoint(val owner: String, val key: String, val value: Long)

@Dao
interface CollectionDao {
    @Query("""
        SELECT owner, kind, uid, payload, updated, deleted, 0 AS pending
        FROM SyncRow WHERE owner = :owner AND deleted = 0
        ORDER BY kind, uid
    """)
    fun observe(owner: String): Flow<List<SyncRow>>

    @Query("SELECT * FROM SyncRow WHERE owner = :owner AND kind = :kind AND uid = :uid")
    fun get(owner: String, kind: String, uid: String): SyncRow?

    @Query("SELECT * FROM SyncRow WHERE owner = :owner AND kind = :kind AND uid IN (:ids)")
    fun getBatch(owner: String, kind: String, ids: List<String>): List<SyncRow>

    @Query("SELECT * FROM SyncRow WHERE owner = :owner AND kind = :kind AND deleted = 0")
    fun active(owner: String, kind: String): List<SyncRow>

    @Query("SELECT uid FROM SyncRow WHERE owner = :owner AND kind = :kind")
    fun known(owner: String, kind: String): List<String>

    @Query("SELECT * FROM SyncRow WHERE owner = :owner AND pending = 1 ORDER BY updated, uid")
    fun pending(owner: String): List<SyncRow>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun put(row: SyncRow)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun putBatch(rows: List<SyncRow>)

    @Query("SELECT value FROM SyncPoint WHERE owner = :owner AND `key` = :key")
    fun point(owner: String, key: String): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun put(point: SyncPoint)

    @Query("DELETE FROM SyncPoint WHERE owner = :owner")
    fun resetPoints(owner: String)

    @Query("DELETE FROM SyncPoint WHERE `key` = 'active'")
    fun clearActive()
}

internal fun CollectionDao.rowsById(owner: String, kind: String, ids: Collection<String>): Map<String, SyncRow> =
    buildMap {
        for (batch in ids.chunked(500)) {
            for (row in getBatch(owner, kind, batch)) put(row.uid, row)
        }
    }

@Database(entities = [SyncRow::class, SyncPoint::class], version = 1, exportSchema = true)
abstract class CollectionDatabase : RoomDatabase() {
    abstract fun rows(): CollectionDao
}
