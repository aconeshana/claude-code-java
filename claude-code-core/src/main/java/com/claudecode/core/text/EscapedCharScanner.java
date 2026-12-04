package com.claudecode.core.text;

/** Scans for a character that is not escaped by a preceding backslash. */
public final class EscapedCharScanner {

    private EscapedCharScanner() {
    }

    /**
     * Returns the index of the first unescaped occurrence of {@code ch}, or {@code -1} when there
     * is none.
     */
    public static int findFirstUnescaped(String str, char ch) {
        if (str == null) return -1;
        for (int i = 0; i < str.length(); i++) {
            if (str.charAt(i) == ch && isUnescaped(str, i)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Returns the index of the last unescaped occurrence of {@code ch}, or {@code -1} when there
     * is none.
     */
    public static int findLastUnescaped(String str, char ch) {
        if (str == null) return -1;
        for (int i = str.length() - 1; i >= 0; i--) {
            if (str.charAt(i) == ch && isUnescaped(str, i)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isUnescaped(String str, int index) {
        int backslashes = 0;
        for (int j = index - 1; j >= 0 && str.charAt(j) == '\\'; j--) {
            backslashes++;
        }
        return backslashes % 2 == 0;
    }
}