package com.focuscoin.app

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.room.withTransaction
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.min
import kotlin.math.ceil
import kotlin.math.roundToInt

data class TimerSnapshot(
    val sessionId: String = "",
    val status: String = "IDLE",
    val startedAt: Long = 0L,
    val plannedMinutes: Int = 0,
    val elapsedBeforeResume: Long = 0L,
    val resumedAt: Long = 0L,
    val subjectPlanId: String? = null,
    val subjectName: String = ""
) {
    fun elapsedAt(now: Long): Long = elapsedBeforeResume +
        if (status == "RUNNING" && resumedAt > 0L) (now - resumedAt).coerceAtLeast(0L) else 0L
}

data class PreferenceState(
    val balanceCents: Int = 0,
    val coinPerMinuteCents: Int = 100,
    val dailyCoinCap: Int = 210,
    val completionBonus: Int = 10,
    val studyAppDailyBonusCapCoins: Int = 60,
    val emergencyUnlockEnabled: Boolean = true,
    val emergencyUnlockMinutes: Int = 10,
    val lastEmergencyUnlockDate: String = "",
    val onboardingComplete: Boolean = false,
    val breakBalanceMinutes: Int = 0,
    val breakStudyRemainderMinutes: Int = 0,
    val breakUntil: Long = 0L,
    val timer: TimerSnapshot = TimerSnapshot()
) {
    val balance: Double get() = balanceCents / 100.0
    val coinPerMinute: Double get() = coinPerMinuteCents / 100.0
}

sealed interface UnlockResult {
    data class Success(val until: Long, val durationMinutes: Int) : UnlockResult
    data class InsufficientCoins(val missing: Int) : UnlockResult
    data object EmergencyUnavailable : UnlockResult
    data object AppNotSelected : UnlockResult
}

sealed interface DailyAttendancePurchaseResult {
    data object Purchased : DailyAttendancePurchaseResult
    data object AlreadyPurchased : DailyAttendancePurchaseResult
    data class InsufficientCoins(val missing: Int) : DailyAttendancePurchaseResult
    data object Failed : DailyAttendancePurchaseResult
}

class FocusCoinRepository(
    private val database: FocusCoinDatabase,
    private val store: DataStore<Preferences>
) {
    private val lockDao = database.appLockDao()
    private val studyBonusAppDao = database.studyBonusAppDao()
    private val studyPlanDao = database.studyPlanDao()
    private val subjectPlanDao = database.subjectPlanDao()
    private val dailyLearningMemoDao = database.dailyLearningMemoDao()
    private val sessionDao = database.studySessionDao()
    private val transactionDao = database.coinTransactionDao()
    private val attendanceDao = database.dailyAttendancePurchaseDao()
    private val mutex = Mutex()

    private object Keys {
        val balanceCents = intPreferencesKey("coin_balance_cents")
        val legacyBalance = intPreferencesKey("coin_balance")
        val rateCents = intPreferencesKey("coin_per_minute_cents")
        val legacyRate = intPreferencesKey("coin_per_minute")
        val dailyCoinCap = intPreferencesKey("daily_coin_cap")
        val bonus = intPreferencesKey("completion_bonus")
        val studyAppDailyBonusCap = intPreferencesKey("study_app_daily_bonus_cap")
        val emergencyEnabled = booleanPreferencesKey("emergency_enabled")
        val emergencyMinutes = intPreferencesKey("emergency_minutes")
        val lastEmergencyDate = stringPreferencesKey("last_emergency_date")
        val onboarding = booleanPreferencesKey("onboarding_complete")
        val breakBalance = intPreferencesKey("planned_break_balance_minutes")
        val breakStudyRemainder = intPreferencesKey("planned_break_study_remainder_minutes")
        val breakUntil = longPreferencesKey("planned_break_until")
        val timerId = stringPreferencesKey("timer_session_id")
        val timerStatus = stringPreferencesKey("timer_status")
        val timerStartedAt = longPreferencesKey("timer_started_at")
        val timerPlanned = intPreferencesKey("timer_planned_minutes")
        val timerElapsed = longPreferencesKey("timer_elapsed_before_resume")
        val timerResumedAt = longPreferencesKey("timer_resumed_at")
        val timerSubjectPlanId = stringPreferencesKey("timer_subject_plan_id")
        val timerSubjectName = stringPreferencesKey("timer_subject_name")
        val taxProcessedThrough = stringPreferencesKey("tax_processed_through")
    }

    val preferenceFlow: Flow<PreferenceState> = store.data.map { p ->
        PreferenceState(
            balanceCents = (p[Keys.balanceCents] ?: ((p[Keys.legacyBalance] ?: 0).toLong() * 100L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()).coerceAtLeast(0),
            coinPerMinuteCents = (p[Keys.rateCents] ?: ((p[Keys.legacyRate] ?: 1) * 100)).coerceIn(1, 10_000),
            dailyCoinCap = (p[Keys.dailyCoinCap] ?: 210).coerceIn(0, 100_000),
            completionBonus = (p[Keys.bonus] ?: 10).coerceIn(0, 1000),
            studyAppDailyBonusCapCoins = (p[Keys.studyAppDailyBonusCap] ?: 60).coerceIn(0, 10_000),
            emergencyUnlockEnabled = p[Keys.emergencyEnabled] ?: true,
            emergencyUnlockMinutes = (p[Keys.emergencyMinutes] ?: 10).coerceIn(1, 60),
            lastEmergencyUnlockDate = p[Keys.lastEmergencyDate] ?: "",
            onboardingComplete = p[Keys.onboarding] ?: false,
            breakBalanceMinutes = (p[Keys.breakBalance] ?: 0).coerceAtLeast(0),
            breakStudyRemainderMinutes = (p[Keys.breakStudyRemainder] ?: 0).coerceIn(0, 24),
            breakUntil = p[Keys.breakUntil] ?: 0L,
            timer = TimerSnapshot(
                sessionId = p[Keys.timerId] ?: "",
                status = p[Keys.timerStatus] ?: "IDLE",
                startedAt = p[Keys.timerStartedAt] ?: 0L,
                plannedMinutes = p[Keys.timerPlanned] ?: 0,
                elapsedBeforeResume = p[Keys.timerElapsed] ?: 0L,
                resumedAt = p[Keys.timerResumedAt] ?: 0L,
                subjectPlanId = p[Keys.timerSubjectPlanId]?.takeIf { it.isNotBlank() },
                subjectName = p[Keys.timerSubjectName] ?: ""
            )
        )
    }

    val appLocks: Flow<List<AppLockEntity>> = lockDao.observeAll()
    val studyBonusApps: Flow<List<StudyBonusAppEntity>> = studyBonusAppDao.observeAll()
    val studyPlans: Flow<List<StudyPlanEntity>> = studyPlanDao.observeAll()
    val subjectPlans: Flow<List<SubjectPlanEntity>> = subjectPlanDao.observeAll()
    val dailyLearningMemos: Flow<List<DailyLearningMemoEntity>> = dailyLearningMemoDao.observeAll()
    val sessions: Flow<List<StudySessionEntity>> = sessionDao.observeAll()
    val transactions: Flow<List<CoinTransactionEntity>> = transactionDao.observeAll()
    val attendancePurchases: Flow<List<DailyAttendancePurchaseEntity>> = attendanceDao.observeAll()

    suspend fun purchaseDailyAttendance(now: Long = System.currentTimeMillis()): DailyAttendancePurchaseResult = mutex.withLock {
        processMissedAttendanceTaxesLocked(now)
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now))
        if (attendanceDao.get(date) != null) return@withLock DailyAttendancePurchaseResult.AlreadyPurchased
        val price = 150
        val preferences = preferenceFlow.firstValue()
        if (preferences.balance < price) {
            return@withLock DailyAttendancePurchaseResult.InsufficientCoins(ceil(price - preferences.balance).toInt())
        }
        val purchased = database.withTransaction {
            if (attendanceDao.insertIgnore(DailyAttendancePurchaseEntity(date, now, price)) == -1L) {
                false
            } else {
                val transactionInserted = transactionDao.insertIgnore(
                    CoinTransactionEntity("attendance:$date", now, "SPEND", price * 100, memo = "일일 출석 구매")
                ) != -1L
                if (!transactionInserted) attendanceDao.delete(date)
                transactionInserted
            }
        }
        if (!purchased) return@withLock DailyAttendancePurchaseResult.AlreadyPurchased
        store.edit { p -> p[Keys.balanceCents] = (preferences.balanceCents - price * 100).coerceAtLeast(0) }
        DailyAttendancePurchaseResult.Purchased
    }

    suspend fun reconcileBalance() = mutex.withLock {
        val ledgerBalance = transactionDao.netCoinBalance().coerceAtLeast(0)
        store.edit { it[Keys.balanceCents] = ledgerBalance }
    }

    /** Applies one 50% tax for each completed day without an attendance purchase. */
    suspend fun processMissedAttendanceTaxes(now: Long = System.currentTimeMillis()) = mutex.withLock {
        processMissedAttendanceTaxesLocked(now)
    }

    private suspend fun processMissedAttendanceTaxesLocked(now: Long) {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now))
        val savedThrough = store.data.first()[Keys.taxProcessedThrough]
        val through: String
        if (savedThrough.isNullOrBlank()) {
            val yesterday = shiftDate(today, -1)
            val priorDay = shiftDate(yesterday, -1)
            val savedSettings = store.data.first()
            val hasExistingCoins = (savedSettings[Keys.legacyBalance] ?: 0) > 0 || transactionDao.netCoinBalance() > 0
            through = if (hasExistingCoins) priorDay else yesterday
            store.edit { it[Keys.taxProcessedThrough] = through }
        } else through = savedThrough
        var date = shiftDate(through, 1)
        while (date < today) {
            if (attendanceDao.get(date) == null) {
                database.withTransaction {
                    val taxId = "attendance-tax:$date"
                    if (transactionDao.getTransaction(taxId) == null) {
                        val balance = transactionDao.netCoinBalance().coerceAtLeast(0)
                        val tax = balance / 2
                        if (tax > 0) transactionDao.insertIgnore(
                            CoinTransactionEntity(taxId, now, "TAX", tax, memo = "미출석 세금 · 잔액의 50%")
                        )
                    }
                }
            }
            store.edit { it[Keys.taxProcessedThrough] = date }
            date = shiftDate(date, 1)
        }
        val balance = transactionDao.netCoinBalance().coerceAtLeast(0)
        store.edit { it[Keys.balanceCents] = balance }
    }

    suspend fun finishOnboarding() { store.edit { it[Keys.onboarding] = true } }
    suspend fun setCoinPerMinute(value: Double) {
        val cents = (value.coerceIn(0.01, 100.0) * 100.0).roundToInt().coerceIn(1, 10_000)
        store.edit { it[Keys.rateCents] = cents }
    }
    suspend fun setDailyCoinCap(value: Int) { store.edit { it[Keys.dailyCoinCap] = value.coerceIn(0, 100_000) } }
    suspend fun setCompletionBonus(value: Int) { store.edit { it[Keys.bonus] = value.coerceIn(0, 1000) } }
    suspend fun setStudyAppDailyBonusCap(value: Int) {
        store.edit { it[Keys.studyAppDailyBonusCap] = value.coerceIn(0, 10_000) }
    }
    suspend fun setEmergencyEnabled(value: Boolean) { store.edit { it[Keys.emergencyEnabled] = value } }
    suspend fun setEmergencyMinutes(value: Int) { store.edit { it[Keys.emergencyMinutes] = value.coerceIn(1, 60) } }

    suspend fun upsertAppLock(
        packageName: String,
        appName: String,
        selected: Boolean,
        duration: Int? = null,
        cost: Int? = null
    ) {
        if (!selected) {
            lockDao.delete(packageName)
            return
        }
        val old = lockDao.get(packageName)
        val defaults = unlockDefaults(appName, packageName)
        lockDao.upsert(
            AppLockEntity(
                packageName = packageName,
                appName = appName,
                isLocked = selected,
                unlockDurationMinutes = (duration ?: old?.unlockDurationMinutes ?: defaults.first).coerceIn(1, 240),
                unlockCostCoins = (cost ?: old?.unlockCostCoins ?: defaults.second).coerceIn(1, 10000),
                unlockedUntil = old?.unlockedUntil ?: 0L
            )
        )
    }

    suspend fun updateUnlockPricing(packageName: String, duration: Int, cost: Int) {
        val old = lockDao.get(packageName) ?: return
        lockDao.upsert(old.copy(unlockDurationMinutes = duration.coerceIn(1, 240), unlockCostCoins = cost.coerceIn(1, 10000)))
    }

    suspend fun setStudyBonusApp(
        packageName: String,
        appName: String,
        enabled: Boolean,
        currentUsageMillis: Long?
    ) = mutex.withLock {
        if (!enabled) {
            studyBonusAppDao.delete(packageName)
            return@withLock
        }
        val old = studyBonusAppDao.get(packageName)
        studyBonusAppDao.upsert(
            StudyBonusAppEntity(
                packageName = packageName,
                appName = appName,
                isEnabled = true,
                usageDay = todayKey(),
                lastUsageMillis = currentUsageMillis ?: 0L,
                remainderMillis = old?.remainderMillis ?: 0L,
                rewardedMinutes = old?.rewardedMinutes ?: 0L
            )
        )
    }

    suspend fun saveStudyPlan(plan: StudyPlanEntity) = studyPlanDao.upsert(plan.copy(
        title = plan.title.trim().take(60),
        weekdaysMask = if (plan.dateEpochDay == null) plan.weekdaysMask and 0x7F else 0,
        startMinute = plan.startMinute.coerceIn(0, 1439),
        endMinute = plan.endMinute.coerceIn(1, 1440),
        allowedPackages = plan.allowedPackageSet().joinToString(",")
    ))

    suspend fun deleteStudyPlan(id: String) = studyPlanDao.delete(id)

    suspend fun saveSubjectPlan(plan: SubjectPlanEntity) = subjectPlanDao.upsert(plan.copy(
        subjectName = plan.subjectName.trim().take(40),
        dailyGoalMinutes = plan.dailyGoalMinutes.coerceIn(5, 1440)
    ))

    suspend fun deleteSubjectPlan(id: String) = subjectPlanDao.delete(id)

    suspend fun saveDailyLearningMemo(date: String, content: String) {
        val oneLine = content.replace(Regex("\\s+"), " ").trim().take(200)
        if (oneLine.isBlank()) dailyLearningMemoDao.delete(date)
        else dailyLearningMemoDao.upsert(DailyLearningMemoEntity(date, oneLine, System.currentTimeMillis()))
    }

    suspend fun startPlannedBreak(minutes: Int): Boolean = mutex.withLock {
        val preferences = preferenceFlow.firstValue()
        if (preferences.timer.status in setOf("RUNNING", "PAUSED") || preferences.breakUntil > System.currentTimeMillis()) return@withLock false
        val duration = minutes.coerceIn(1, 60)
        if (preferences.breakBalanceMinutes < duration) return@withLock false
        store.edit { p ->
            p[Keys.breakBalance] = (preferences.breakBalanceMinutes - duration).coerceAtLeast(0)
            p[Keys.breakUntil] = System.currentTimeMillis() + duration * 60_000L
        }
        true
    }

    suspend fun finishPlannedBreak() = mutex.withLock {
        val now = System.currentTimeMillis()
        val current = preferenceFlow.firstValue()
        if (current.breakUntil <= now) return@withLock
        val unusedMinutes = ((current.breakUntil - now) / 60_000L).toInt().coerceAtLeast(0)
        store.edit { p ->
            p[Keys.breakBalance] = (current.breakBalanceMinutes + unusedMinutes).coerceAtLeast(0)
            p[Keys.breakUntil] = 0L
        }
    }

    /** Sets a usage baseline before a timer starts or when monitoring first becomes available. */
    suspend fun baselineStudyBonusUsage(currentUsage: Map<String, Long>) = mutex.withLock {
        val today = todayKey()
        studyBonusAppDao.observeAll().first().filter { it.isEnabled }.forEach { selected ->
            val current = currentUsage[selected.packageName] ?: return@forEach
            studyBonusAppDao.upsert(selected.copy(usageDay = today, lastUsageMillis = current))
        }
    }

    /** Credits selected app foreground minutes only while the focus timer is running. */
    suspend fun collectStudyBonusUsage(currentUsage: Map<String, Long>, timerRunning: Boolean) = mutex.withLock {
        val today = todayKey()
        val now = System.currentTimeMillis()
        processMissedAttendanceTaxesLocked(now)
        val preferences = preferenceFlow.firstValue()
        val dayStart = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val alreadyEarnedToday = transactionDao.earnedCoinsBetween(dayStart, now)
        val appBonusAlreadyEarned = transactionDao.studyAppBonusCoins(dayStart, now)
        var remainingDailyCapCents = min(
            (preferences.dailyCoinCap * 100L - alreadyEarnedToday).coerceAtLeast(0L),
            (preferences.studyAppDailyBonusCapCoins * 100L - appBonusAlreadyEarned).coerceAtLeast(0L)
        )
        studyBonusAppDao.observeAll().first().filter { it.isEnabled }.forEach { selected ->
            val current = currentUsage[selected.packageName] ?: return@forEach
            if (selected.usageDay != today || current < selected.lastUsageMillis) {
                studyBonusAppDao.upsert(selected.copy(usageDay = today, lastUsageMillis = current))
                return@forEach
            }

            val delta = (current - selected.lastUsageMillis).coerceAtLeast(0L)
            val accumulated = selected.remainderMillis + if (timerRunning) delta else 0L
            val eligibleMinutes = accumulated / 60_000L
            val bonusMinutes = eligibleMinutes.coerceAtMost(remainingDailyCapCents / 100L)
            remainingDailyCapCents -= bonusMinutes * 100L
            val updated = selected.copy(
                lastUsageMillis = current,
                remainderMillis = if (remainingDailyCapCents == 0L || bonusMinutes < eligibleMinutes) 0L else accumulated % 60_000L,
                rewardedMinutes = selected.rewardedMinutes + bonusMinutes
            )
            if (bonusMinutes <= 0L) {
                studyBonusAppDao.upsert(updated)
                return@forEach
            }

            val amount = (bonusMinutes * 100L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val transaction = CoinTransactionEntity(
                id = "study-app:${UUID.randomUUID()}",
                createdAt = System.currentTimeMillis(),
                type = "BONUS",
                amount = amount,
                relatedPackageName = selected.packageName,
                memo = "공부 앱 보너스 · ${selected.appName} · ${bonusMinutes}분",
                durationMinutes = eligibleMinutes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            )
            val inserted = database.withTransaction {
                val row = transactionDao.insertIgnore(transaction)
                if (row != -1L) studyBonusAppDao.upsert(updated)
                row != -1L
            }
            if (inserted) {
                store.edit { p -> p[Keys.balanceCents] = (currentBalanceCents(p) + amount).coerceAtLeast(0) }
            }
        }
    }

    suspend fun startTimer(subjectPlanId: String? = null, subjectName: String = "") = mutex.withLock {
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        store.edit { p ->
            p[Keys.timerId] = id
            p[Keys.timerStatus] = "RUNNING"
            p[Keys.timerStartedAt] = now
            p[Keys.timerPlanned] = 0
            p[Keys.timerElapsed] = 0L
            p[Keys.timerResumedAt] = now
            p[Keys.timerSubjectPlanId] = subjectPlanId.orEmpty()
            p[Keys.timerSubjectName] = subjectName.take(40)
        }
    }

    suspend fun pauseTimer() = mutex.withLock {
        val current = preferenceFlow.firstValue()
        if (current.timer.status != "RUNNING") return@withLock
        val elapsed = current.timer.elapsedAt(System.currentTimeMillis())
        store.edit { p ->
            p[Keys.timerElapsed] = elapsed
            p[Keys.timerResumedAt] = 0L
            p[Keys.timerStatus] = "PAUSED"
        }
    }

    suspend fun resumeTimer() = mutex.withLock {
        val current = preferenceFlow.firstValue()
        if (current.timer.status != "PAUSED") return@withLock
        store.edit { p ->
            p[Keys.timerStatus] = "RUNNING"
            p[Keys.timerResumedAt] = System.currentTimeMillis()
        }
    }

    suspend fun finishTimer(): Int? = mutex.withLock {
        processMissedAttendanceTaxesLocked(System.currentTimeMillis())
        val current = preferenceFlow.firstValue()
        val timer = current.timer
        if (timer.sessionId.isBlank() || timer.status !in setOf("RUNNING", "PAUSED")) return@withLock null
        val now = System.currentTimeMillis()
        val elapsed = timer.elapsedAt(now)
        val plannedMillis = timer.plannedMinutes * 60_000L
        val completed = if (timer.plannedMinutes > 0) min(elapsed, plannedMillis) else elapsed
        val full = timer.plannedMinutes > 0 && elapsed >= plannedMillis
        val minutes = (completed / 60_000L).toInt().coerceAtLeast(0)
        val totalStudyMinutes = current.breakStudyRemainderMinutes + minutes
        val breakEarnedMinutes = totalStudyMinutes / 25 * 5
        val breakRemainder = totalStudyMinutes % 25
        val todayStart = startOfDate(SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now)))
        val dailyEarned = transactionDao.earnedCoinsBetween(todayStart, now)
        var remainingCap = (current.dailyCoinCap.toLong() * 100L - dailyEarned).coerceAtLeast(0L)
        val studyEarnCents = (minutes.toLong() * current.coinPerMinuteCents).coerceAtMost(Int.MAX_VALUE.toLong())
        val earnedCents = min(studyEarnCents, remainingCap).toInt()
        remainingCap -= earnedCents
        val completionBonusCents = if (full) min(current.completionBonus.toLong() * 100L, remainingCap).toInt() else 0
        val studyAppBonusCents = transactionDao.studyAppBonusCoins(timer.startedAt, now)
        val totalEarnedCents = earnedCents + completionBonusCents + studyAppBonusCents
        val session = StudySessionEntity(
            id = timer.sessionId,
            startedAt = timer.startedAt,
            endedAt = now,
            plannedMinutes = timer.plannedMinutes,
            completedMinutes = minutes,
            status = if (timer.plannedMinutes == 0 || full) "COMPLETED" else "ABANDONED",
            earnedCoins = totalEarnedCents,
            subjectPlanId = timer.subjectPlanId,
            subjectName = timer.subjectName,
            breakEarnedMinutes = breakEarnedMinutes
        )
        val inserted = database.withTransaction {
            if (sessionDao.insertIgnore(session) == -1L) false else {
                if (earnedCents > 0) transactionDao.insertIgnore(CoinTransactionEntity("${timer.sessionId}:earn", now, "EARN", earnedCents, memo = "공부 ${minutes}분"))
                if (completionBonusCents > 0) transactionDao.insertIgnore(CoinTransactionEntity("${timer.sessionId}:bonus", now, "BONUS", completionBonusCents, memo = "집중 세션 완주 보너스"))
                true
            }
        }
        val balanceAfterSettlement = transactionDao.netCoinBalance().coerceAtLeast(0)
        store.edit { p ->
            if (inserted) {
                p[Keys.breakBalance] = ((p[Keys.breakBalance] ?: 0) + breakEarnedMinutes).coerceAtLeast(0)
                p[Keys.breakStudyRemainder] = breakRemainder
            }
            p[Keys.balanceCents] = balanceAfterSettlement
            p[Keys.timerId] = ""
            p[Keys.timerStatus] = "IDLE"
            p[Keys.timerStartedAt] = 0L
            p[Keys.timerPlanned] = 0
            p[Keys.timerElapsed] = 0L
            p[Keys.timerResumedAt] = 0L
            p[Keys.timerSubjectPlanId] = ""
            p[Keys.timerSubjectName] = ""
        }
        if (inserted) totalEarnedCents else 0
    }

    suspend fun refreshTimer(): Int? {
        val current = preferenceFlow.firstValue()
        if (current.timer.status in setOf("RUNNING", "PAUSED") && current.timer.plannedMinutes > 0 &&
            current.timer.elapsedAt(System.currentTimeMillis()) >= current.timer.plannedMinutes * 60_000L
        ) return finishTimer()
        return null
    }

    suspend fun unlock(packageName: String, emergency: Boolean): UnlockResult = mutex.withLock {
        processMissedAttendanceTaxesLocked(System.currentTimeMillis())
        val config = lockDao.get(packageName) ?: return@withLock UnlockResult.AppNotSelected
        if (!config.isLocked) return@withLock UnlockResult.AppNotSelected
        val now = System.currentTimeMillis()
        if (config.unlockedUntil > now) return@withLock UnlockResult.Success(config.unlockedUntil, 0)
        val prefs = preferenceFlow.firstValue()
        val duration = if (emergency) prefs.emergencyUnlockMinutes else config.unlockDurationMinutes
        if (emergency) {
            val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(now))
            if (!prefs.emergencyUnlockEnabled || prefs.lastEmergencyUnlockDate == today) {
                return@withLock UnlockResult.EmergencyUnavailable
            }
            val until = maxOf(config.unlockedUntil, now) + duration * 60_000L
            val inserted = database.withTransaction {
                val row = transactionDao.insertIgnore(
                    CoinTransactionEntity("emergency:$today", now, "EMERGENCY_UNLOCK", 0, packageName, "긴급 해제 ${duration}분", duration)
                )
                if (row == -1L) false else {
                    lockDao.upsert(config.copy(unlockedUntil = until))
                    true
                }
            }
            if (!inserted) return@withLock UnlockResult.EmergencyUnavailable
            store.edit { it[Keys.lastEmergencyDate] = today }
            return@withLock UnlockResult.Success(until, duration)
        } else {
            if (prefs.balance < config.unlockCostCoins) {
                return@withLock UnlockResult.InsufficientCoins(ceil(config.unlockCostCoins - prefs.balance).toInt())
            }
            val until = maxOf(config.unlockedUntil, now) + duration * 60_000L
            database.withTransaction {
                transactionDao.insertIgnore(
                    CoinTransactionEntity(UUID.randomUUID().toString(), now, "SPEND", config.unlockCostCoins * 100, packageName, "${config.appName} 이용권", duration)
                )
                lockDao.upsert(config.copy(unlockedUntil = until))
            }
            store.edit { p -> p[Keys.balanceCents] = (prefs.balanceCents - config.unlockCostCoins * 100).coerceAtLeast(0) }
            return@withLock UnlockResult.Success(until, duration)
        }
    }

    suspend fun resetAll() = withContext(Dispatchers.IO) {
        mutex.withLock {
            database.clearAllTables()
            store.edit { it.clear() }
        }
    }

    suspend fun getAppLock(packageName: String): AppLockEntity? = lockDao.get(packageName)

    suspend fun currentPreferences(): PreferenceState = preferenceFlow.firstValue()

    private suspend fun addTransactionOnce(transaction: CoinTransactionEntity) {
        val inserted = transactionDao.insertIgnore(transaction)
        if (inserted != -1L) {
            store.edit { p -> p[Keys.balanceCents] = (currentBalanceCents(p) + transaction.amount).coerceAtLeast(0) }
        }
    }

    private fun currentBalanceCents(preferences: Preferences): Int =
        (preferences[Keys.balanceCents] ?: ((preferences[Keys.legacyBalance] ?: 0).toLong() * 100L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()).coerceAtLeast(0)

    private suspend fun Flow<PreferenceState>.firstValue(): PreferenceState = first()

    private fun unlockDefaults(name: String, packageName: String): Pair<Int, Int> {
        val text = (name + packageName).lowercase(Locale.ROOT)
        return when {
            listOf("youtube", "유튜브", "netflix", "넷플", "tving", "티빙", "disney", "웨이브").any(text::contains) -> 60 to 60
            listOf("instagram", "인스타", "facebook", "페이스북", "tiktok", "틱톡", "twitter", "threads", "카카오톡").any(text::contains) -> 30 to 35
            listOf("game", "게임", "pubg", "roblox", "롤", "minecraft", "마인크래프트").any(text::contains) -> 30 to 45
            else -> 30 to 30
        }
    }

    private fun todayKey(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun shiftDate(date: String, days: Int): String = Calendar.getInstance().apply {
        time = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(date) ?: Date()
        add(Calendar.DAY_OF_YEAR, days)
    }.let { SimpleDateFormat("yyyy-MM-dd", Locale.US).format(it.time) }

    private fun startOfDate(date: String): Long = Calendar.getInstance().apply {
        time = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(date) ?: Date()
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis
}
