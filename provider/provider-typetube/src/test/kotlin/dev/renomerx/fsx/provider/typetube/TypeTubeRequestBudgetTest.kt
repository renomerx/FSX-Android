/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.provider.typetube

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

class TypeTubeRequestBudgetTest {
    @Test
    fun `conservative minute ceiling allows twenty then blocks without retrying`() = runTest {
        var now = 1_735_689_600_000L
        val budget = TypeTubeRequestBudget.inMemoryForTest({ now })

        repeat(TypeTubeRequestBudget.DEFAULT_REQUESTS_PER_MINUTE) {
            assertThat(budget.reserveRequest()).isInstanceOf(TypeTubeBudgetDecision.Allowed::class.java)
        }
        val denied = budget.reserveRequest() as TypeTubeBudgetDecision.Rejected
        assertThat(denied.kind).isEqualTo(TypeTubeFailureKind.RATE_LIMITED)
        assertThat(denied.retryAfterSeconds).isEqualTo(60L)

        now += 60_001L
        assertThat(budget.reserveRequest()).isInstanceOf(TypeTubeBudgetDecision.Allowed::class.java)
    }

    @Test
    fun `local daily ceiling is persisted and does not depend on minute resets`() = runTest {
        var now = 1_735_732_800_000L // UTC midday, leaving room for the rolling-minute test windows.
        val store = MemoryTypeTubeBudgetStore()
        val budget = TypeTubeRequestBudget.inMemoryForTest({ now }, store)

        repeat(TypeTubeRequestBudget.DEFAULT_REQUESTS_PER_DAY) { index ->
            if (index > 0 && index % TypeTubeRequestBudget.DEFAULT_REQUESTS_PER_MINUTE == 0) {
                now += 60_001L
            }
            assertThat(budget.reserveRequest()).isInstanceOf(TypeTubeBudgetDecision.Allowed::class.java)
        }
        val nextProcessInstance = TypeTubeRequestBudget.inMemoryForTest({ now }, store)
        val denied = nextProcessInstance.reserveRequest() as TypeTubeBudgetDecision.Rejected
        assertThat(denied.kind).isEqualTo(TypeTubeFailureKind.DAILY_QUOTA_EXHAUSTED)
        assertThat(denied.snapshot.dailyRemaining).isEqualTo(0)
    }

    @Test
    fun `lower server minute limit is obeyed and higher server limit never raises local cap`() = runTest {
        var now = 1_735_689_600_000L
        val lowLimit = TypeTubeRequestBudget.inMemoryForTest({ now })
        assertThat(lowLimit.reserveRequest()).isInstanceOf(TypeTubeBudgetDecision.Allowed::class.java)
        lowLimit.recordRateLimit(
            TypeTubeRateLimitSnapshot(limitPerMinute = 2, remainingThisMinute = 1, resetAfterSeconds = 60),
            statusCode = 200,
        )
        assertThat(lowLimit.reserveRequest()).isInstanceOf(TypeTubeBudgetDecision.Allowed::class.java)
        val lowerLimitBlock = lowLimit.reserveRequest() as TypeTubeBudgetDecision.Rejected
        assertThat(lowerLimitBlock.kind).isEqualTo(TypeTubeFailureKind.RATE_LIMITED)

        now += 60_001L
        val highLimit = TypeTubeRequestBudget.inMemoryForTest({ now })
        highLimit.recordRateLimit(
            TypeTubeRateLimitSnapshot(limitPerMinute = 100, remainingThisMinute = 100),
            statusCode = 200,
        )
        repeat(TypeTubeRequestBudget.DEFAULT_REQUESTS_PER_MINUTE) {
            assertThat(highLimit.reserveRequest()).isInstanceOf(TypeTubeBudgetDecision.Allowed::class.java)
        }
        val highLimitBlock = highLimit.reserveRequest() as TypeTubeBudgetDecision.Rejected
        assertThat(highLimitBlock.kind).isEqualTo(TypeTubeFailureKind.RATE_LIMITED)
    }

    @Test
    fun `429 retry after blocks manual attempts and is not automatically retried`() = runTest {
        var now = 1_735_689_600_000L
        val budget = TypeTubeRequestBudget.inMemoryForTest({ now })
        assertThat(budget.reserveRequest()).isInstanceOf(TypeTubeBudgetDecision.Allowed::class.java)
        budget.recordRateLimit(
            TypeTubeRateLimitSnapshot(retryAfterSeconds = 45),
            statusCode = 429,
        )
        val blocked = budget.reserveRequest() as TypeTubeBudgetDecision.Rejected
        assertThat(blocked.kind).isEqualTo(TypeTubeFailureKind.RATE_LIMITED)
        assertThat(blocked.retryAfterSeconds).isEqualTo(45L)

        now += 46_000L
        assertThat(budget.reserveRequest()).isInstanceOf(TypeTubeBudgetDecision.Allowed::class.java)
    }

    @Test
    fun `untrusted server delay hints are capped before provider cooldown arithmetic`() = runTest {
        val now = 1_735_689_600_000L
        val budget = TypeTubeRequestBudget.inMemoryForTest({ now })
        assertThat(budget.reserveRequest()).isInstanceOf(TypeTubeBudgetDecision.Allowed::class.java)
        budget.recordRateLimit(
            TypeTubeRateLimitSnapshot(retryAfterSeconds = Long.MAX_VALUE),
            statusCode = 429,
        )
        val blocked = budget.reserveRequest() as TypeTubeBudgetDecision.Rejected
        assertThat(blocked.retryAfterSeconds).isEqualTo(TypeTubeRequestBudget.MAX_SERVER_DELAY_SECONDS)
    }

    @Test
    fun `missing 429 retry after uses one conservative minute and clock rollback fails closed`() = runTest {
        var now = 1_735_689_600_000L
        val budget = TypeTubeRequestBudget.inMemoryForTest({ now })
        assertThat(budget.reserveRequest()).isInstanceOf(TypeTubeBudgetDecision.Allowed::class.java)
        budget.recordRateLimit(TypeTubeRateLimitSnapshot(), statusCode = 429)
        val rateLimited = budget.reserveRequest() as TypeTubeBudgetDecision.Rejected
        assertThat(rateLimited.retryAfterSeconds).isEqualTo(60L)

        now += 60_001L
        assertThat(budget.reserveRequest()).isInstanceOf(TypeTubeBudgetDecision.Allowed::class.java)
        now -= 1L
        val rollback = budget.reserveRequest() as TypeTubeBudgetDecision.Rejected
        assertThat(rollback.kind).isEqualTo(TypeTubeFailureKind.CLOCK_ROLLBACK)
    }

    @Test
    fun `utc date boundary resets only local daily estimate`() = runTest {
        val nowAtDayEnd = 1_735_775_999_000L
        var now = nowAtDayEnd
        val store = MemoryTypeTubeBudgetStore()
        val budget = TypeTubeRequestBudget.inMemoryForTest({ now }, store)
        assertThat(budget.reserveRequest()).isInstanceOf(TypeTubeBudgetDecision.Allowed::class.java)
        now = 1_735_776_001_000L
        val nextDay = budget.reserveRequest() as TypeTubeBudgetDecision.Allowed
        assertThat(nextDay.snapshot.dailyRemaining).isEqualTo(TypeTubeRequestBudget.DEFAULT_REQUESTS_PER_DAY - 1)
    }
}
