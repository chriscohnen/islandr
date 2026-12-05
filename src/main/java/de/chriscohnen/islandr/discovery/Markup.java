package de.chriscohnen.islandr.discovery;

/**
 * Reads one element out of text that a device on the network sent us (an HTML page's
 * {@code <title>}, a UPnP description's {@code <friendlyName>}).
 *
 * <p>Done with plain searches rather than a regular expression: a pattern such as
 * {@code <title>\s*(.*?)\s*</title>} backtracks quadratically on a page that opens the tag and
 * never closes it, and the text here comes from whatever answers on the scanned address. The
 * input is already capped in size, so it was never a hang, but a search that is linear by
 * construction needs no such argument.
 */
public final class Markup {

    private Markup() {}

    /** The text between the first {@code open} and the next {@code close}, ignoring case, or null. */
    public static String between(String text, String open, String close) {
        int start = indexOfIgnoreCase(text, open, 0);
        if (start < 0) return null;
        start += open.length();
        int end = indexOfIgnoreCase(text, close, start);
        return end < 0 ? null : text.substring(start, end);
    }

    private static int indexOfIgnoreCase(String text, String needle, int from) {
        for (int i = from; i <= text.length() - needle.length(); i++) {
            if (text.regionMatches(true, i, needle, 0, needle.length())) return i;
        }
        return -1;
    }
}
