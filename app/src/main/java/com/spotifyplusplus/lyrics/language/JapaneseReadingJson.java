package com.spotifyplusplus.lyrics.language;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.spotifyplusplus.lyrics.Json;

import java.util.ArrayList;

import static com.spotifyplusplus.lyrics.LyricUtils.isBlank;

/**
 * Canonical JSON codec for a provider- or cache-carried {@code JapaneseReading} object.
 *
 * <p>The reading model lives in this package ({@link SpicyJapaneseChineseProcessor.JapaneseReading}),
 * so the codec does too. {@code fromJson} is wired at the provider parse boundary
 * ({@code LyricsParser.parseJapaneseReading}); the writer stays in the cache layer until that
 * class is reworked, so only the read half is carried here.
 */
public final class JapaneseReadingJson {
    private JapaneseReadingJson() {
    }

    public static SpicyJapaneseChineseProcessor.JapaneseReading fromJson(JsonObject object) {
        return fromJson(object, "");
    }

    public static SpicyJapaneseChineseProcessor.JapaneseReading fromJson(
            JsonObject object, String fallbackSourceText) {
        JsonObject reading = Json.optObject(object, "JapaneseReading", "japaneseReading");
        if (reading == null) return null;
        String sourceText = Json.optString(reading, "sourceText", "SourceText");
        if (isBlank(sourceText)) sourceText = fallbackSourceText;
        String romaji = Json.optString(reading, "romaji", "Romaji");
        JsonArray furiganaArray = Json.optArray(reading, "furigana", "Furigana");
        ArrayList<SpicyJapaneseChineseProcessor.FuriganaSegment> furigana = new ArrayList<>();
        if (furiganaArray != null) {
            for (JsonElement segmentElement : furiganaArray) {
                if (!segmentElement.isJsonObject()) continue;
                JsonObject segment = segmentElement.getAsJsonObject();
                int start = (int) Json.optDouble(segment, 0d, "start", "Start");
                int end = (int) Json.optDouble(segment, 0d, "end", "End");
                String kana = Json.optString(segment, "reading", "Reading");
                if (isBlank(kana) || end <= start) continue;
                furigana.add(new SpicyJapaneseChineseProcessor.FuriganaSegment(start, end, kana));
            }
        }
        JsonArray groupsArray = Json.optArray(reading, "groups", "Groups");
        ArrayList<SpicyJapaneseChineseProcessor.ReadingGroup> groups = new ArrayList<>();
        if (groupsArray != null) {
            for (JsonElement groupElement : groupsArray) {
                if (!groupElement.isJsonObject()) continue;
                JsonObject group = groupElement.getAsJsonObject();
                int start = (int) Json.optDouble(group, 0d, "start", "Start");
                int end = (int) Json.optDouble(group, 0d, "end", "End");
                String groupRomaji = Json.optString(group, "romaji", "Romaji");
                if (isBlank(groupRomaji) || end <= start) continue;
                groups.add(new SpicyJapaneseChineseProcessor.ReadingGroup(start, end, groupRomaji));
            }
        }
        if (isBlank(sourceText) && isBlank(romaji) && furigana.isEmpty()) return null;
        return SpicyJapaneseChineseProcessor.finalizeParsedJapaneseReading(
                new SpicyJapaneseChineseProcessor.JapaneseReading(
                        sourceText, romaji, furigana, groups));
    }
}
