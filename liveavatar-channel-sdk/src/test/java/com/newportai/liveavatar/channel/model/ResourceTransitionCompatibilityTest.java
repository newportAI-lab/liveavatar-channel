package com.newportai.liveavatar.channel.model;

import com.newportai.liveavatar.channel.util.JsonUtil;
import org.junit.Test;

import static org.junit.Assert.*;

public class ResourceTransitionCompatibilityTest {
    private ResourceTransitionData parse(String duration) throws Exception {
        String json = "{\"event\":\"scene.resourceTransition\",\"futureEnvelope\":{},\"data\":{"
                + (duration == null ? "" : "\"nextDurationMs\":" + duration + ",")
                + "\"previousResourceId\":\"a\",\"nextResourceId\":\"b\",\"message\":\"ok\",\"futureData\":[]}}";
        Message envelope = JsonUtil.fromJson(json);
        ResourceTransitionData data = JsonUtil.convertData(envelope.getData(), ResourceTransitionData.class);
        assertEquals("a", data.getPreviousResourceId());
        assertEquals("b", data.getNextResourceId());
        assertEquals("ok", data.getMessage());
        assertTrue(data.hasRequiredResourceIds());
        return data;
    }

    @Test
    public void positiveIntegerAndLongMaximumAreRetained() throws Exception {
        assertEquals(Long.valueOf(12500), parse("12500").getNextDurationMs());
        assertEquals(Long.valueOf(Long.MAX_VALUE), parse("9223372036854775807").getNextDurationMs());
    }

    @Test
    public void absentAndInvalidDurationsPreserveTheOriginalEvent() throws Exception {
        for (String value : new String[]{null, "null", "0", "-1", "true", "false", "\"12500\"", "1.5", "12500.0", "{}", "[1,{\"nested\":true}]", "9223372036854775808"}) {
            assertNull("value=" + value, parse(value).getNextDurationMs());
        }
        assertEquals(Long.valueOf(12500), parse("12500").getNextDurationMs());
        assertNull(parse(null).getNextDurationMs());
    }

    @Test
    public void originalConstructorAndOptionalSerializationRemainCompatible() throws Exception {
        ResourceTransitionData data = new ResourceTransitionData("a", "b", "original-message");
        assertEquals("original-message", data.getMessage());
        assertNull(data.getNextDurationMs());
        assertFalse(JsonUtil.toJson(data).contains("nextDurationMs"));
        data.setNextDurationMs(12500L);
        assertTrue(JsonUtil.toJson(data).contains("\"nextDurationMs\":12500"));
        data.setNextDurationMs(0L);
        assertNull(data.getNextDurationMs());
    }
}
