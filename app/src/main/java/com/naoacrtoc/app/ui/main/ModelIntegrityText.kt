package com.naoacrtoc.app.ui.main

import android.content.Context
import androidx.annotation.StringRes
import com.naoacrtoc.app.R
import com.naoacrtoc.app.speech.ModelIntegrityChecker

/** 手动完整性深检结果 → 有限本地化提示资源（不展示路径或异常原文）。 */
@StringRes
fun modelIntegrityOutcomeRes(outcome: ModelIntegrityChecker.Outcome): Int = when {
    outcome.nothingToCheck -> R.string.settings_integrity_nothing
    outcome.clean -> R.string.settings_integrity_ok
    else -> R.string.settings_integrity_issues
}

@StringRes
fun modelIntegrityErrorRes(error: ModelIntegrityChecker.CheckError): Int = when (error) {
    ModelIntegrityChecker.CheckError.CANCELED -> R.string.settings_integrity_canceled
    ModelIntegrityChecker.CheckError.UNKNOWN -> R.string.settings_integrity_failed
}

/** 组装本地化结果文案，仅使用有限计数。 */
fun modelIntegrityOutcomeMessage(
    ctx: Context,
    outcome: ModelIntegrityChecker.Outcome,
): String {
    val res = modelIntegrityOutcomeRes(outcome)
    return when {
        outcome.nothingToCheck -> ctx.getString(res)
        outcome.clean -> ctx.getString(res, outcome.checked)
        else -> ctx.getString(
            res,
            outcome.checked,
            outcome.passed,
            outcome.missing,
            outcome.sizeMismatch,
            outcome.hashMismatch,
            outcome.unreadable,
        )
    }
}
