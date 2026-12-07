package com.bluedeck.data.repository

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CommandOutcomeTest {
    private fun records(json: String) = JsonParser.parseString(json).asJsonObject

    @Test fun readsMessageId() = assertEquals("abc-123", europeMessageId("""{"retCode":"S","resCode":"0000","resMsg":{},"msgId":"abc-123"}"""))
    @Test fun missingMessageIdIsNull() = assertNull(europeMessageId("""{"retCode":"S"}"""))
    @Test fun blankBodyIsNull() = assertNull(europeMessageId(""))
    @Test fun success() = assertEquals(CommandOutcome.CONFIRMED,
        europeCommandOutcome(records("""{"resMsg":[{"recordId":"x","result":null},{"recordId":"abc","result":"success"}]}"""), "abc"))
    @Test fun failed() = assertEquals(CommandOutcome.FAILED,
        europeCommandOutcome(records("""{"resMsg":[{"recordId":"abc","result":"fail"}]}"""), "abc"))
    @Test fun noResponse() = assertEquals(CommandOutcome.NO_RESPONSE,
        europeCommandOutcome(records("""{"resMsg":[{"recordId":"abc","result":"non-response"}]}"""), "abc"))
    @Test fun nullResultIsPending() = assertEquals(CommandOutcome.PENDING,
        europeCommandOutcome(records("""{"resMsg":[{"recordId":"abc","result":null}]}"""), "abc"))
    @Test fun notListedYet() = assertEquals(CommandOutcome.NOT_LISTED,
        europeCommandOutcome(records("""{"resMsg":[{"recordId":"other","result":"success"}]}"""), "abc"))
    @Test fun unexpectedShapeIsUnknown() = assertEquals(CommandOutcome.UNKNOWN,
        europeCommandOutcome(records("""{"resMsg":{"oops":1}}"""), "abc"))
}
