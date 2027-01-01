package com.ravic.emitracker

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase

@Entity(tableName = "customer_accounts")
data class AccountEntity(
    @PrimaryKey val id: String,
    val payload: String
)

@Dao
interface AccountDao {
    @Query("SELECT * FROM customer_accounts ORDER BY id")
    suspend fun getAll(): List<AccountEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(accounts: List<AccountEntity>)

    @Query("DELETE FROM customer_accounts WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)
}

@Database(entities = [AccountEntity::class], version = 1, exportSchema = false)
abstract class EmiDatabase : RoomDatabase() {
    abstract fun accountDao(): AccountDao
}
