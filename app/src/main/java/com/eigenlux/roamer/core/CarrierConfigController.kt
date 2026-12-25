package com.eigenlux.roamer.core

import android.annotation.SuppressLint
import android.content.Context
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import com.eigenlux.roamer.R
import kotlin.time.TimeSource

/**
 * Orchestrates SIM enumeration, triggers instrumentation operations for override/restore,
 * and polls telephony state to confirm applied changes.
 */
object CarrierConfigController {

    private const val TAG = "RoamerCtl"

    private const val POLL_TIMEOUT_MS = 5000L
    private const val POLL_INTERVAL_MS = 120L

    /**
     * Result status for carrier config operations.
     */
    data class Result(
        val ok: Boolean,
        val output: String,
        val total: Int = 1,
        val succeeded: Int = if (ok) 1 else 0,
        val partiallyApplied: Int = 0,
    ) {
        val partial: Boolean get() = partiallyApplied > 0 || succeeded in 1 until total

        /**
         * Merges the results of two consecutive operations into one report.
         */
        operator fun plus(other: Result): Result = Result(
            ok = ok && other.ok,
            // The transient result message shows only the first line.
            output = if (ok && !other.ok) "${other.output}\n$output" else "$output\n${other.output}",
            total = total + other.total,
            succeeded = succeeded + other.succeeded,
            partiallyApplied = partiallyApplied + other.partiallyApplied,
        )
    }

    /**
     * Enumerates active SIM slots and constructs corresponding [SimInfo] instances.
     */
    @SuppressLint("MissingPermission")
    fun loadSims(ctx: Context): List<SimInfo> {
        val sm = ctx.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE) as SubscriptionManager
        val subs = runCatching { sm.activeSubscriptionInfoList }.getOrNull().orEmpty()
        val iccIds = runCatching { PrivilegedSubscriptionReader.readIccIds() }.getOrDefault(emptyMap())
        val defaultSubId = if (subs.size >= 2) {
            runCatching { SubscriptionManager.getDefaultSubscriptionId() }
                .getOrDefault(SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        } else {
            SubscriptionManager.INVALID_SUBSCRIPTION_ID
        }
        return subs.map { info ->
            val subId = info.subscriptionId
            val tm = tmFor(ctx, subId)
            val op = tm.simOperator.orEmpty()
            val effectiveIso = tm.simCountryIso.orEmpty()
            val curCarrier = tm.simOperatorName.ifBlank { info.carrierName?.toString().orEmpty() }
            val realIso = MccUtil.countryFromMcc(op)
            val overridden = realIso.isNotBlank() && effectiveIso.isNotBlank() &&
                !realIso.equals(effectiveIso, ignoreCase = true)
            val realCarrier = runCatching { tm.simCarrierIdName?.toString().orEmpty() }
                .getOrDefault("").ifBlank { if (!overridden) curCarrier else "" }
            SimInfo(
                slot = info.simSlotIndex + 1,
                subId = subId,
                carrierName = curCarrier,
                countryIso = effectiveIso,
                mcc = op.take(3),
                mnc = if (op.length > 3) op.substring(3) else "",
                iccId = iccIds[subId] ?: info.iccId.orEmpty(),
                realCountryIso = realIso,
                realCarrierName = realCarrier,
                overridden = overridden,
                isDefaultSub = subId == defaultSubId,
            )
        }
    }

    fun setOverride(ctx: Context, subId: Int, iso: String?, name: String?): Result =
        setOverrideAll(ctx, listOf(subId), iso, name)

    fun restore(ctx: Context, subId: Int): Result = restoreAll(ctx, listOf(subId))

    /**
     * Triggers override operation for multiple SIM subscriptions and polls for state confirmation.
     */
    fun setOverrideAll(ctx: Context, subIds: List<Int>, iso: String?, name: String?): Result {
        if (!ShizukuManager.hasPermission()) return Result(false, ctx.getString(R.string.err_shizuku_unavailable))
        if (subIds.isEmpty()) return Result(false, ctx.getString(R.string.err_no_target_sim))
        val wantIso = iso?.takeIf { it.isNotBlank() }?.lowercase()
        val wantName = name?.takeIf { it.isNotBlank() }
        if (wantIso == null && wantName == null) return Result(false, ctx.getString(R.string.err_empty_override))
        val extras = buildMap {
            put("action", "set"); put("subId", subIds.joinToString(","))
            wantIso?.let { put("iso", it) }
            wantName?.let { put("name", it) }
        }
        return runCatching {
            val outcome = InstrumentationTrigger.trigger(ctx, extras)
            verifyOverride(ctx, subIds, wantIso, wantName, outcome)
        }.getOrElse { fail(ctx, ctx.getString(R.string.op_override), it) }
    }

    internal fun verifyOverride(
        ctx: Context,
        subIds: List<Int>,
        wantIso: String?,
        wantName: String?,
        outcome: InstrumentationOutcome?,
    ): Result {
        val op = ctx.getString(R.string.op_override)
        if (outcome?.ok == false) return rejected(ctx, op, subIds, outcome)
        val checks = awaitSettled(subIds, outcome) { subId -> readBack(ctx, subId, wantIso, wantName) }
        return summarize(ctx, op, subIds, checks, "iso='${wantIso ?: "-"}' name='${wantName ?: "-"}'", outcome)
    }

    /**
     * Triggers restore operation for multiple SIM subscriptions and polls until real ISO is reflected.
     */
    fun restoreAll(ctx: Context, subIds: List<Int>): Result =
        revertAll(ctx, subIds, "restore", R.string.op_restore, R.string.detail_iso_restored)

    /**
     * Writes back the real values and clears the override layer of multiple SIM subscriptions
     * unconditionally. Recovers SIMs that [restoreAll] cannot target because they are not detected
     * as overridden.
     */
    fun clearAll(ctx: Context, subIds: List<Int>): Result =
        revertAll(ctx, subIds, "clear", R.string.op_clear, R.string.detail_layer_cleared)

    private fun revertAll(ctx: Context, subIds: List<Int>, action: String, opRes: Int, detailRes: Int): Result {
        if (!ShizukuManager.hasPermission()) return Result(false, ctx.getString(R.string.err_shizuku_unavailable))
        if (subIds.isEmpty()) return Result(false, ctx.getString(R.string.err_no_target_sim))
        val realIsos = subIds.associateWith { MccUtil.countryFromMcc(tmFor(ctx, it).simOperator.orEmpty()) }
        val op = ctx.getString(opRes)
        return runCatching {
            val outcome = InstrumentationTrigger.trigger(ctx, mapOf("action" to action, "subId" to subIds.joinToString(",")))
            if (outcome?.ok == false) return@runCatching rejected(ctx, op, subIds, outcome)
            val checks = awaitSettled(subIds, outcome) { subId -> readBack(ctx, subId, realIsos[subId], null) }
            summarize(ctx, op, subIds, checks, ctx.getString(detailRes), outcome)
        }.getOrElse { fail(ctx, op, it) }
    }

    /** A single read of the requested fields. Restore may have no known ISO to verify. */
    internal class Readback(
        val wantIso: String?,
        val wantName: String?,
        val iso: String?,
        val name: String?,
    ) {
        val isoMismatch = !wantIso.isNullOrBlank() && !wantIso.equals(iso, ignoreCase = true)
        val nameMismatch = !wantName.isNullOrBlank() && wantName != name
        val complete = !isoMismatch && !nameMismatch
        val partial = !wantIso.isNullOrBlank() && !wantName.isNullOrBlank() && isoMismatch != nameMismatch
    }

    private fun readBack(ctx: Context, subId: Int, wantIso: String?, wantName: String?): Readback {
        val tm = runCatching { tmFor(ctx, subId) }.getOrNull()
        // SubscriptionInfo.carrierName is a display fallback, not proof that the SIM reports the name.
        val iso = if (wantIso.isNullOrBlank()) null else runCatching { tm?.simCountryIso }.getOrNull()
        val name = if (wantName.isNullOrBlank()) null else runCatching { tm?.simOperatorName }.getOrNull()
        return Readback(wantIso, wantName, iso, name)
    }

    /** All SIMs share one deadline. Report the same sample that ended the poll. */
    internal fun awaitSettled(
        subIds: List<Int>,
        outcome: InstrumentationOutcome?,
        timeoutMs: Long = POLL_TIMEOUT_MS,
        read: (Int) -> Readback,
    ): Map<Int, Readback> {
        val candidates = subIds - outcome?.failures?.keys.orEmpty()
        val start = TimeSource.Monotonic.markNow()
        while (true) {
            val checks = candidates.associateWith(read)
            val remaining = timeoutMs - start.elapsedNow().inWholeMilliseconds
            if (checks.values.all { it.complete } || remaining <= 0) return checks
            Thread.sleep(minOf(remaining, POLL_INTERVAL_MS))
        }
    }

    private fun rejected(ctx: Context, op: String, subIds: List<Int>, outcome: InstrumentationOutcome): Result =
        Result(
            ok = false,
            output = ctx.getString(R.string.result_fail, op, outcome.error.orEmpty()),
            total = subIds.size,
            succeeded = 0,
        )

    private fun summarize(
        ctx: Context,
        verb: String,
        subIds: List<Int>,
        checks: Map<Int, Readback>,
        detail: String,
        outcome: InstrumentationOutcome?,
    ): Result {
        val total = subIds.size
        val failed = subIds.filter { checks[it]?.complete != true }
        val n = total - failed.size
        val partial = checks.values.count { it.partial }
        val output = when {
            total == 1 && partial == 1 -> ctx.getString(
                if (checks.getValue(subIds.single()).nameMismatch) R.string.result_override_iso_only
                else R.string.result_override_name_only,
            )
            partial > 0 -> ctx.getString(R.string.result_override_mixed, n, partial, total - n - partial)
            total == 1 -> if (n == 1) ctx.getString(R.string.result_single_success, verb, detail)
                else ctx.getString(R.string.result_single_timeout, verb, POLL_TIMEOUT_MS.toInt(), detail)
            n == total -> ctx.getString(R.string.result_all_success, verb, total, detail)
            n == 0 -> ctx.getString(R.string.result_all_fail, verb, total, detail)
            else -> ctx.getString(R.string.result_partial, verb, n, total, failed.joinToString(","))
        }
        val message = buildString {
            append(output)
            outcome?.failures?.forEach { (id, reason) -> append("\nsubId=$id: $reason") }
            for ((id, check) in checks) {
                if (check.isoMismatch) {
                    append('\n').append(mismatch(ctx, id, R.string.field_country, check.wantIso, check.iso))
                }
                if (check.nameMismatch) {
                    append('\n').append(mismatch(ctx, id, R.string.field_carrier, check.wantName, check.name))
                    Diagnostics.carrierNameConfig(ctx, id)?.let { append('\n').append(it) }
                }
            }
        }
        return Result(ok = n == total, output = message, total = total, succeeded = n, partiallyApplied = partial)
    }

    private fun mismatch(ctx: Context, id: Int, field: Int, expected: String?, actual: String?): String =
        if (actual.isNullOrBlank()) {
            ctx.getString(R.string.detail_override_unavailable, id, ctx.getString(field), expected)
        } else {
            ctx.getString(R.string.detail_override_mismatch, id, ctx.getString(field), expected, actual)
        }

    private fun tmFor(ctx: Context, subId: Int): TelephonyManager =
        (ctx.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager)
            .createForSubscriptionId(subId)

    private fun fail(ctx: Context, op: String, t: Throwable): Result {
        Log.e(TAG, "$op failed", t)
        val cause = generateSequence(t) { it.cause }.last()
        return Result(false, ctx.getString(R.string.result_fail, op, cause.message ?: cause.javaClass.simpleName))
    }
}
