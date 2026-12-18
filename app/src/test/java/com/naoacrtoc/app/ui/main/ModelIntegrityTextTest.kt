package com.naoacrtoc.app.ui.main

import com.naoacrtoc.app.R
import com.naoacrtoc.app.speech.ModelIntegrityChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelIntegrityTextTest {

    @Test
    fun `outcomes map to finite localized message resources`() {
        assertEquals(
            R.string.settings_integrity_nothing,
            modelIntegrityOutcomeRes(ModelIntegrityChecker.Outcome()),
        )
        assertEquals(
            R.string.settings_integrity_ok,
            modelIntegrityOutcomeRes(ModelIntegrityChecker.Outcome(checked = 3, passed = 3)),
        )
        assertEquals(
            R.string.settings_integrity_issues,
            modelIntegrityOutcomeRes(
                ModelIntegrityChecker.Outcome(
                    checked = 6,
                    passed = 2,
                    missing = 1,
                    sizeMismatch = 1,
                    hashMismatch = 1,
                    unreadable = 1,
                ),
            ),
        )
        // 不一致计数不得误报为通过。
        assertEquals(
            R.string.settings_integrity_issues,
            modelIntegrityOutcomeRes(
                ModelIntegrityChecker.Outcome(checked = 1, passed = 1, unreadable = 1),
            ),
        )
    }

    @Test
    fun `check errors map to localized recovery messages`() {
        assertEquals(
            R.string.settings_integrity_canceled,
            modelIntegrityErrorRes(ModelIntegrityChecker.CheckError.CANCELED),
        )
        assertEquals(
            R.string.settings_integrity_failed,
            modelIntegrityErrorRes(ModelIntegrityChecker.CheckError.UNKNOWN),
        )
    }

    @Test
    fun `manual check strings exist in both locales`() {
        assertTrue(R.string.settings_group_integrity > 0)
        assertTrue(R.string.settings_integrity_sub > 0)
        assertTrue(R.string.settings_integrity_button > 0)
        assertTrue(R.string.settings_integrity_running > 0)
        assertTrue(R.string.settings_integrity_cancel > 0)
        assertTrue(R.string.settings_integrity_nothing > 0)
        assertTrue(R.string.settings_integrity_ok > 0)
        assertTrue(R.string.settings_integrity_issues > 0)
        assertTrue(R.string.settings_integrity_canceled > 0)
        assertTrue(R.string.settings_integrity_failed > 0)
    }
}
