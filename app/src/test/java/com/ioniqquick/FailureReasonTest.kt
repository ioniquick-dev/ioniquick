package com.ioniqquick

import org.junit.Assert.assertEquals
import org.junit.Test

class FailureReasonTest {
    @Test fun endedSessionWins() = assertEquals("sign-in ended", failureReason(401, false))
    @Test fun exceptionHasNoCode() = assertEquals("no answer: network or sign-in renewal", failureReason(null, true))
    @Test fun authCode() = assertEquals("sign-in refused, HTTP 401", failureReason(401, true))
    @Test fun gatewayTimeout() = assertEquals("car or Hyundai timed out, HTTP 504", failureReason(504, true))
    @Test fun serverError() = assertEquals("Hyundai server error, HTTP 502", failureReason(502, true))
    @Test fun otherRefusal() = assertEquals("Hyundai refused, HTTP 400", failureReason(400, true))
}
