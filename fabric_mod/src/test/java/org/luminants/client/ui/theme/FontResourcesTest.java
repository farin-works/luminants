package org.luminants.client.ui.theme;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import net.minecraft.client.gui.font.providers.GlyphProviderDefinition;
import net.minecraft.client.gui.font.providers.ProviderReferenceDefinition;
import net.minecraft.client.gui.font.providers.TrueTypeGlyphProviderDefinition;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

import java.awt.Font;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** Font paths use Minecraft's 26.2 TTF loader semantics, not ordinary texture paths. */
class FontResourcesTest {
    private static final String FONT_DEFINITION = "assets/luminants/font/ui.json";

    @Test
    void uiFontIsResolvableByMinecraftAndFallsBackToVanilla() throws Exception {
        JsonArray providers;
        try (InputStream stream = resource(FONT_DEFINITION)) {
            providers = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8))
                    .getAsJsonObject().getAsJsonArray("providers");
        }
        assertEquals(2, providers.size(), "Inter must precede the vanilla fallback");

        var ttf = GlyphProviderDefinition.MAP_CODEC.codec()
                .parse(JsonOps.INSTANCE, providers.get(0)).getOrThrow();
        var inter = assertInstanceOf(TrueTypeGlyphProviderDefinition.class, ttf);
        assertEquals(Identifier.fromNamespaceAndPath("luminants", "inter.ttf"), inter.location());

        // TrueTypeGlyphProviderDefinition.load() in 26.2 calls location.withPrefix("font/").
        Identifier resolved = inter.location().withPrefix("font/");
        try (InputStream ignored = resource("assets/" + resolved.getNamespace() + "/" + resolved.getPath())) {
            assertNotNull(ignored);
        }

        var fallback = GlyphProviderDefinition.MAP_CODEC.codec()
                .parse(JsonOps.INSTANCE, providers.get(1)).getOrThrow();
        assertEquals(Identifier.withDefaultNamespace("default"),
                assertInstanceOf(ProviderReferenceDefinition.class, fallback).id());

        var styledFont = assertInstanceOf(FontDescription.Resource.class,
                LobbyTheme.text("Игрок Player_123").getStyle().getFont());
        assertEquals(Identifier.fromNamespaceAndPath("luminants", "ui"), styledFont.id());
    }

    @Test
    void bundledInterCoversLatinCyrillicNumbersAndUiPunctuation() throws Exception {
        try (InputStream stream = resource("assets/luminants/font/inter.ttf")) {
            Font inter = Font.createFont(Font.TRUETYPE_FONT, stream);
            String[] required = {
                    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_",
                    "ÀÁÂÃÄÅÆÇÈÉÊËÌÍÎÏÐÑÒÓÔÕÖØÙÚÛÜÝÞßæœčšž",
                    "АБВГДЕЁЖЗИЙКЛМНОПРСТУФХЦЧШЩЪЫЬЭЮЯ",
                    "абвгдеёжзийклмнопрстуфхцчшщъыьэюя",
                    "ҐґЄєІіЇїЎў",
                    "!@#$%^&*()-+=[]{};:'\"\\|,./<>?№₽€§©®™",
                    "—–…•·×✓●○←→▼"
            };
            for (String sample : required) {
                int missingAt = inter.canDisplayUpTo(sample);
                assertEquals(-1, missingAt, () -> "Inter missing U+"
                        + Integer.toHexString(sample.codePointAt(missingAt)).toUpperCase()
                        + " from " + sample);
            }
        }
    }

    private static InputStream resource(String path) {
        InputStream result = FontResourcesTest.class.getClassLoader().getResourceAsStream(path);
        assertNotNull(result, "Missing bundled font resource: " + path);
        return result;
    }
}
