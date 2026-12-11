package com.neko.music.plugin.runtime;

import com.neko.music.util.LrcValidator;
import com.neko.music.util.NekoLyrics;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginMusicIngestImplTest {

    @Test
    void richLyricsAreConvertedToValidatedLrcBeforeIngest() {
        NekoLyrics.Document document = NekoLyrics.document(List.of(
                new NekoLyrics.Line(1_000, 2_000, "Hello", "你好", null, false,
                        List.of(new NekoLyrics.Word(1_000, 2_000, "Hello")))));

        String plain = PluginMusicIngestImpl.plainLyricsForValidation(
                NekoLyrics.FORMAT, NekoLyrics.serialize(document));
        byte[] bytes = plain.getBytes(StandardCharsets.UTF_8);
        LrcValidator.ValidationResult result =
                LrcValidator.validate(new ByteArrayInputStream(bytes), bytes.length);

        assertTrue(result.isValid(), result.getErrorMessage());
        assertTrue(plain.contains("[00:01.000]Hello"));
        assertTrue(plain.contains("{\"你好\"}"));
    }
}
