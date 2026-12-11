package com.spotifyplusplus.lyrics.ai;

import com.spotifyplusplus.lyrics.session.LayerKind;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The one place a Meaning reply is read, and the one place the gateway's reasoning effort is
 * spelled.
 *
 * <p>Meaning is asked for JSON, and JSON is what a good answer looks like. Two things around it
 * still have to be handled here rather than in an adapter:
 *
 * <ul>
 *   <li><b>Numbered lines.</b> Some gateways answer the JSON request in numbered plain text
 *       anyway — one line per item, in request order. Reading that instead of failing the chunk
 *       costs nothing and saves a billed repair attempt; the mapping is the request's own
 *       numbering, so no text is guessed onto a row.</li>
 *   <li><b>Echoed voice tags.</b> A multi-voice request carries a layout-only voice hint per item,
 *       and a model that has been told about voices sometimes writes the marker back —
 *       {@code (A)}, {@code (B)}, {@code (BG)}, or the bracketed forms. That marker is layout, not
 *       lyric: left in place it is displayed as text on the row, so it is stripped unless the
 *       source line itself starts with one.</li>
 * </ul>
 *
 * <p>Sound keeps its JSON contract untouched: its baseline and orthography rules are a separate
 * migration, and its rows are not written in lines the model numbers.
 *
 * <p>{@link #gatewayReasoningEffort} lives here because the effort is a property of how this wire
 * is spoken, not of the lyric content: it is read from the configuration token the owner's choice
 * produced and carried on the request that the adapter builds its body from.
 */
public final class AiTextWire {

    /** Marker a configuration token carries when an effort was chosen for the wire. */
    static final String REASONING_MARKER = "+reasoning=";

    /**
     * Prefixes whose effort is already spoken by the adapter's own trait block (a routed gateway's
     * {@code reasoning} object, DeepSeek's {@code reasoning_effort}). Repeating it here would put
     * two contradictory efforts in one body.
     */
    private static final String ROUTED_PREFIX = "openrouter";
    private static final String DEEPSEEK_PREFIX = "deepseek";

    private static final Pattern NUMBERED = Pattern.compile(
            "^\\s*(?:[*_]{1,2})?(\\d{1,4})(?:[*_]{1,2})?\\s*[.):：、](?:[*_]{1,2})?\\s?(.*)$");

    /** A leading layout-only voice tag, in the two forms the prompt vocabulary allows. */
    private static final Pattern ECHOED_VOICE_TAG = Pattern.compile(
            "^(?:\\((?:A|B|BG)\\)|\\[(?:A|B|BG)\\])(?:\\s+(.*))?$");

    private AiTextWire() {
    }

    /**
     * The reasoning effort the adapter should ask a self-supplied gateway for, or {@code ""}.
     *
     * <p>Only the custom choice reaches here with a marker: OpenRouter and DeepSeek write their own
     * effort, and Gemini has no such block. Empty therefore means "send no reasoning block", which
     * is what every request looked like before the row existed.
     */
    public static String gatewayReasoningEffort(AiProviderConfig config) {
        if (config == null) return "";
        String version = AiText.nz(config.providerVersion);
        if (version.startsWith(ROUTED_PREFIX) || version.startsWith(DEEPSEEK_PREFIX)) return "";
        int marker = version.indexOf(REASONING_MARKER);
        if (marker < 0) return "";
        return AiText.trim(version.substring(marker + REASONING_MARKER.length()));
    }

    /**
     * Reads one reply into the validator's raw item list.
     *
     * <p>A JSON body is read exactly as before, then voice tags are stripped from its text. A body
     * that is not JSON is read as numbered lines for Meaning, and is a protocol failure anywhere
     * else — the same outcome the JSON-only reader produced.
     */
    public static List<Object> readItems(String raw, List<AiRequestItem> requested,
                                         LayerKind layer) {
        String body = AiResponseReader.stripSingleFence(raw);
        if (body.startsWith("{")) {
            List<Object> items = AiResponseReader.readItems(body);
            return layer == LayerKind.MEANING ? stripVoiceTags(items, requested) : items;
        }
        if (layer != LayerKind.MEANING) return AiResponseReader.readItems(body);
        return stripVoiceTags(readNumbered(body, requested), requested);
    }

    /**
     * Maps numbered reply lines onto the requested items.
     *
     * @throws AiProtocolException {@code no_numbered_lines} when nothing in the reply is numbered
     */
    private static List<Object> readNumbered(String body, List<AiRequestItem> requested) {
        int size = requested == null ? 0 : requested.size();
        Map<Integer, StringBuilder> texts = new LinkedHashMap<>();
        Set<Integer> duplicated = new HashSet<>();
        Integer current = null;
        boolean numbered = false;
        String[] lines = body.split("\n", -1);
        for (String line : lines) {
            Matcher match = NUMBERED.matcher(line);
            if (match.matches()) {
                numbered = true;
                int number;
                try {
                    number = Integer.parseInt(match.group(1));
                } catch (NumberFormatException notANumber) {
                    current = null;
                    continue;
                }
                // A number outside the request cannot be attached to any row, so it is dropped
                // rather than guessed onto a neighbour.
                if (number < 1 || number > size) {
                    current = null;
                    continue;
                }
                if (texts.containsKey(number)) duplicated.add(number);
                texts.put(number, new StringBuilder(AiText.trim(match.group(2))));
                current = number;
                continue;
            }
            String trimmed = AiText.trim(line);
            if (current == null || trimmed.isEmpty() || trimmed.startsWith("```")) continue;
            StringBuilder text = texts.get(current);
            if (text == null) continue;
            if (text.length() > 0) text.append(' ');
            text.append(trimmed);
        }
        if (!numbered) throw new AiProtocolException("no_numbered_lines");

        List<Object> items = new ArrayList<>(texts.size());
        for (Map.Entry<Integer, StringBuilder> entry : texts.entrySet()) {
            if (duplicated.contains(entry.getKey())) continue;
            AiRequestItem request = requested.get(entry.getKey() - 1);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", request.id);
            item.put("t", entry.getValue().toString());
            items.add(item);
        }
        return items;
    }

    /** Copies the items whose text carries an echoed voice tag, with the tag removed. */
    private static List<Object> stripVoiceTags(List<Object> items, List<AiRequestItem> requested) {
        if (items == null || items.isEmpty()) return items;
        List<Object> out = new ArrayList<>(items.size());
        for (Object raw : items) {
            if (!(raw instanceof Map)) {
                out.add(raw);
                continue;
            }
            Map<?, ?> item = (Map<?, ?>) raw;
            Object id = item.get("id");
            Object text = item.get("t");
            if (!(id instanceof String) || !(text instanceof String)) {
                out.add(raw);
                continue;
            }
            AiRequestItem request = requestItemOf(requested, (String) id);
            String cleaned = stripEchoedVoiceTag((String) text, request);
            if (cleaned.equals(text)) {
                out.add(raw);
                continue;
            }
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : item.entrySet()) {
                copy.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            copy.put("t", cleaned);
            out.add(copy);
        }
        return out;
    }

    /**
     * Removes one leading voice tag from {@code text} unless the source line itself starts with
     * one.
     *
     * <p>A source that is itself tagged keeps its tag: there the marker is lyric content the model
     * was asked to preserve. A bare echoed tag with no translation collapses to empty, so the
     * validator sees the row as blank and re-asks it instead of accepting a marker as a lyric.
     */
    private static String stripEchoedVoiceTag(String text, AiRequestItem request) {
        String source = request == null ? "" : AiText.trim(request.source);
        if (ECHOED_VOICE_TAG.matcher(source).matches()) return text;
        Matcher match = ECHOED_VOICE_TAG.matcher(AiText.trim(text));
        if (!match.matches()) return text;
        String rest = match.group(1);
        return rest == null ? "" : AiText.trim(rest);
    }

    private static AiRequestItem requestItemOf(List<AiRequestItem> requested, String id) {
        if (requested == null || id == null) return null;
        for (AiRequestItem item : requested) {
            if (item != null && id.equals(item.id)) return item;
        }
        return null;
    }
}
