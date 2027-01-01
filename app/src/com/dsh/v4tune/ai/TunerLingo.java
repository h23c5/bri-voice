package com.dsh.v4tune.ai;

/** Subset of BriTune Lookahead lyric classes used by the v4 lookahead network inputs. */
final class TunerLingo {
    static final int C_VOWEL = 0, C_PLOSIVE = 1, C_FRICATIVE = 2, C_NASAL = 3, C_SEMI = 4;
    static final int V_UNKNOWN = 0, V_OPEN = 1, V_MID = 2, V_NARROW = 3;
    private static final String[] INITIALS = {"zh", "ch", "sh", "b", "p", "m", "f", "d", "t", "n", "l", "g", "k", "h", "j", "q", "x", "r", "z", "c", "s", "y", "w"};
    private static final String SENTENCE_END = "，。！？；、,.!?;…～~";
    private TunerLingo() { }

    /** Same pinyin-normalisation rule as BriTune Lookahead.syllable; non-pinyin lyrics return null. */
    static String syllable(String lyric) {
        if (lyric == null) return null;
        StringBuilder raw = new StringBuilder(lyric.length());
        String lower = lyric.trim().toLowerCase(java.util.Locale.ROOT);
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (c == 0x00fc || (c >= 0x01d5 && c <= 0x01dc)) raw.append('v'); else raw.append(c);
        }
        String s = java.text.Normalizer.normalize(raw, java.text.Normalizer.Form.NFD);
        StringBuilder b = new StringBuilder(8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x0300 && c <= 0x036f) continue;
            if (c >= 'a' && c <= 'z') b.append(c);
            else if (c == '\'' || c == '-' || c == '_') continue;
            else if (c >= '0' && c <= '5') continue;
            else if (Character.isLetterOrDigit(c)) return null;
        }
        return b.length() == 0 ? null : b.toString();
    }
    static String initial(String syl) {
        for (int i = 0; i < INITIALS.length; i++) if (syl.startsWith(INITIALS[i])) return INITIALS[i];
        return "";
    }
    static int initialClass(String syl) {
        String in = initial(syl);
        if (in.length() == 0) return C_VOWEL;
        if (in.equals("b") || in.equals("p") || in.equals("d") || in.equals("t") || in.equals("g")
                || in.equals("k") || in.equals("j") || in.equals("q") || in.equals("z") || in.equals("c")
                || in.equals("zh") || in.equals("ch")) return C_PLOSIVE;
        if (in.equals("f") || in.equals("s") || in.equals("sh") || in.equals("x") || in.equals("h")) return C_FRICATIVE;
        if (in.equals("m") || in.equals("n") || in.equals("l") || in.equals("r")) return C_NASAL;
        return C_SEMI;
    }
    static int vowelClass(String syl) {
        String fin = syl.substring(initial(syl).length());
        if (fin.length() == 0) return V_UNKNOWN;
        if (fin.startsWith("ei") || fin.startsWith("ou") || fin.startsWith("ong")) return V_MID;
        if (fin.startsWith("a") || fin.startsWith("o") || fin.startsWith("e")) return fin.equals("er") ? V_MID : V_OPEN;
        return V_NARROW;
    }
    static boolean endsPhrase(String lyric) {
        if (lyric == null) return false;
        String s = lyric.trim();
        return s.length() > 0 && SENTENCE_END.indexOf(s.charAt(s.length() - 1)) >= 0;
    }
}
