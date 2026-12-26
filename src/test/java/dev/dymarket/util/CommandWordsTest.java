package dev.dymarket.util;

import org.junit.jupiter.api.Test;

import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CommandWordsTest {
    @Test void everyTurkishWordFromTheSpecMapsToItsEnglishWord() {
        Map<String, String> spec = Map.ofEntries(Map.entry("yenile", "reload"), Map.entry("dil", "language"), Map.entry("ver", "give"),
                Map.entry("al", "take"), Map.entry("ayarla", "set"), Map.entry("kayıt", "log"), Map.entry("gerial", "rollback"),
                Map.entry("birleştir", "merge"), Map.entry("aktar", "import"), Map.entry("sat", "sell"), Map.entry("kirala", "rent"),
                Map.entry("kaldır", "unlist"), Map.entry("liste", "list"), Map.entry("bilgi", "info"), Map.entry("satınal", "buy"),
                Map.entry("topla", "collect"), Map.entry("iptal", "cancel"), Map.entry("ara", "search"), Map.entry("benim", "mine"),
                Map.entry("gönder", "send"), Map.entry("çevir", "exchange"), Map.entry("otoyenile", "autorenew"),
                Map.entry("ayrıl", "leave"), Map.entry("tahliye", "evict"));
        spec.forEach((turkish, english) -> {
            assertEquals(english, CommandWords.canonical(turkish), turkish);
            assertTrue(CommandWords.is(turkish, english));
            assertEquals(english, CommandWords.canonical(english), "English stays English");
        });
    }

    @Test void turkishLettersAndCaseAreIgnored() {
        assertEquals("buy", CommandWords.canonical("satınal"));
        assertEquals("buy", CommandWords.canonical("SATINAL"));
        assertEquals("unlist", CommandWords.canonical("kaldır"));
        assertEquals("leave", CommandWords.canonical("AYRIL"));
        assertEquals("exchange", CommandWords.canonical("çevir"));
        assertEquals("send", CommandWords.canonical("gönder"));
        assertEquals("info", CommandWords.canonical("BİLGİ"));
        assertEquals("help", CommandWords.canonical("yardım"));
        assertEquals("language", CommandWords.canonical("lang"));
        assertEquals("unlist", CommandWords.canonical("kaldir"));
        assertEquals("buy", CommandWords.canonical("satinal"));
        assertEquals("help", CommandWords.canonical("yardim"));
        assertEquals("send", CommandWords.canonical("gonder"));
        assertEquals("here", CommandWords.canonical("burasi"));
        assertEquals("here", CommandWords.canonical("BURASI"));
        assertEquals("log", CommandWords.canonical("kayit"));
        assertEquals("merge", CommandWords.canonical("birlestir"));
        assertEquals("exchange", CommandWords.canonical("cevir"));
    }

    @Test void foldingDoesNotDependOnTheServerLocale() {
        Locale previous = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"));
            assertEquals("info", CommandWords.canonical("INFO"));
            assertEquals("list", CommandWords.canonical("LIST"));
            assertEquals("give", CommandWords.canonical("GIVE"));
        } finally {
            Locale.setDefault(previous);
        }
    }

    @Test void displayAndUnknownWords() {
        assertEquals("satınal", CommandWords.display("buy", true));
        assertEquals("buy", CommandWords.display("buy", false));
        assertEquals("steve", CommandWords.canonical("Steve"), "names are only folded");
        assertEquals(java.util.List.of("sat", "liste"), CommandWords.choices(true, "sell", "list"));
    }

    @Test void wordsAddedIn120() {
        assertEquals("prices", CommandWords.canonical("fiyatlar"));
        assertEquals("toggle", CommandWords.canonical("değiştir"));
        assertEquals("history", CommandWords.canonical("geçmiş"));
        assertEquals("history", CommandWords.canonical("history"), "history is its own word, not the admin log");
        assertEquals("geçmiş", CommandWords.display("history", true));
    }

    @Test void wordsAddedIn100() {
        assertEquals("request", CommandWords.canonical("iste"));
        assertEquals("accept", CommandWords.canonical("kabul"));
        assertEquals("deny", CommandWords.canonical("reddet"));
        assertEquals("relist", CommandWords.canonical("yenidensat"));
        assertEquals("withdraw", CommandWords.canonical("çek"));
        assertEquals("withdraw", CommandWords.canonical("cek"));
        assertEquals("stats", CommandWords.canonical("İSTATİSTİK"));
        assertEquals("çek", CommandWords.display("withdraw", true));
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String word : CommandWords.turkish().values()) assertTrue(seen.add(CommandWords.plain(word)), word + " means two things");
    }
}
