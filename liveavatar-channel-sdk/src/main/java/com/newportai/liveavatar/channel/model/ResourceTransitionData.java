package com.newportai.liveavatar.channel.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

import java.io.IOException;
import java.math.BigInteger;

/**
 * Data payload for the {@code scene.resourceTransition} event.
 *
 * <p>The platform sends this event to the agent when the renderer is about to
 * switch from one configured video resource to another. The event is delivered
 * over the existing agent WebSocket connection and is scoped by the surrounding
 * {@link Message#getSessionId()}.</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ResourceTransitionData {

    /**
     * ID of the video resource that has just finished or is being switched away from.
     *
     * <p>This field is required. It is the stable business resource ID, not a URL,
     * file path, or display name.</p>
     */
    @JsonProperty("previousResourceId")
    private String previousResourceId;

    /**
     * ID of the video resource that the renderer is about to switch to.
     *
     * <p>This field is required. It is the stable business resource ID, not a URL,
     * file path, or display name.</p>
     */
    @JsonProperty("nextResourceId")
    private String nextResourceId;

    /**
     * Optional human-readable context supplied by the platform.
     *
     * <p>The SDK does not parse this field. Application logic should make
     * decisions from {@link #getPreviousResourceId()} and
     * {@link #getNextResourceId()} instead.</p>
     */
    @JsonProperty("message")
    private String message;

    /**
     * Optional total duration of the next complete video resource, not remaining playback time.
     *
     * <p>The wire field is {@code nextDurationMs}: positive signed 64-bit integer
     * milliseconds ({@code 1} through {@link Long#MAX_VALUE}). Unknown duration is
     * omitted on the wire and exposed as {@code null}. Missing, null, non-positive,
     * out-of-range, or non-integer JSON values are read as {@code null}; the event
     * is delivered when both required resource IDs are valid.</p>
     */
    @JsonProperty("nextDurationMs")
    @JsonDeserialize(using = PositiveDurationDeserializer.class)
    private Long nextDurationMs;

    /**
     * Returns the next complete resource's total duration in milliseconds.
     *
     * @return a positive {@link Long}, or {@code null} when unknown; not remaining playback time
     */
    public Long getNextDurationMs() {
        return nextDurationMs;
    }

    /**
     * Sets the next complete resource's total duration in milliseconds.
     *
     * @param nextDurationMs positive signed 64-bit integer milliseconds ({@code 1}
     *                       through {@link Long#MAX_VALUE}); {@code null} or a
     *                       non-positive value makes the duration unknown
     */
    public void setNextDurationMs(Long nextDurationMs) {
        this.nextDurationMs = nextDurationMs != null && nextDurationMs > 0 ? nextDurationMs : null;
    }

    /** Accepts only positive int64 JSON integers without coercing strings, booleans or decimals. */
    static final class PositiveDurationDeserializer extends JsonDeserializer<Long> {
        @Override
        public Long deserialize(JsonParser parser, DeserializationContext context) throws IOException {
            if (parser.currentToken() == JsonToken.VALUE_NUMBER_INT) {
                BigInteger value = parser.getBigIntegerValue();
                return value.signum() > 0 && value.bitLength() <= 63 ? value.longValue() : null;
            }
            parser.skipChildren();
            return null;
        }
    }

    public ResourceTransitionData() {
    }

    public ResourceTransitionData(String previousResourceId, String nextResourceId, String message) {
        this.previousResourceId = previousResourceId;
        this.nextResourceId = nextResourceId;
        this.message = message;
    }

    public String getPreviousResourceId() {
        return previousResourceId;
    }

    public void setPreviousResourceId(String previousResourceId) {
        this.previousResourceId = previousResourceId;
    }

    public String getNextResourceId() {
        return nextResourceId;
    }

    public void setNextResourceId(String nextResourceId) {
        this.nextResourceId = nextResourceId;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    public boolean hasRequiredResourceIds() {
        return previousResourceId != null && !previousResourceId.trim().isEmpty()
                && nextResourceId != null && !nextResourceId.trim().isEmpty();
    }
}
