package com.spotifyplusplus.settings.values;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * How much reasoning the owner's own gateway is asked to buy (Settings.AI_GATEWAY_REASONING).
 *
 * <p>Only a self-supplied OpenAI-compatible endpoint gets this choice. The official providers
 * answer for themselves — OpenRouter and DeepSeek carry a fixed effort in their wire token, and
 * Gemini has no such knob — so a row that changed them would be a row that silently changed a
 * request the owner never pointed it at.
 *
 * <p>{@link #OFF} is the default on purpose: an install that never opens this row keeps the exact
 * request bytes it sent before, and every record bought under them stays addressable. An effort
 * is part of what was asked for, so choosing one is what puts it into the configuration identity.
 */
public enum AiGatewayReasoning implements StoredValue {
    OFF("Off", ""),
    LOW("Low", "low"),
    MEDIUM("Medium", "medium"),
    HIGH("High", "high");

    /** The value used when the stored label is unknown or absent: ask for nothing. */
    public static final AiGatewayReasoning DEFAULT = OFF;

    private final String label;
    private final String wireEffort;

    AiGatewayReasoning(String label, String wireEffort) {
        this.label = label;
        this.wireEffort = wireEffort;
    }

    @Override
    public String storedLabel() {
        return label;
    }

    @Override
    public boolean isDefault() {
        return this == DEFAULT;
    }

    @Override
    public List<String> legacyLabels() {
        return Collections.unmodifiableList(Arrays.<String>asList());
    }

    /**
     * The effort token a gateway understands, or empty when nothing is asked for.
     *
     * <p>Empty is not "zero effort": it means the request carries no {@code reasoning} block at
     * all, so the endpoint applies its own default and a body that used to be accepted keeps
     * being accepted.
     */
    public String wireEffort() {
        return wireEffort;
    }
}
