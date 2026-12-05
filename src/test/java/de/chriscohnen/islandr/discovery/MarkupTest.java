package de.chriscohnen.islandr.discovery;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MarkupTest {

    @Test
    void between_findsTheElement_ignoringCase() {
        assertThat(Markup.between("<html><TITLE>Router</Title></html>", "<title>", "</title>")).isEqualTo("Router");
    }

    @Test
    void between_keepsSurroundingSpaceForTheCallerToTrim() {
        assertThat(Markup.between("<title>  a b \n</title>", "<title>", "</title>")).isEqualTo("  a b \n");
    }

    @Test
    void between_isNullWhenTheElementIsMissingOrNeverClosed() {
        assertThat(Markup.between("no tags here", "<title>", "</title>")).isNull();
        assertThat(Markup.between("<title>never closed", "<title>", "</title>")).isNull();
    }

    @Test
    void between_takesTheFirstClosingTag() {
        assertThat(Markup.between("<t>a</t><t>b</t>", "<t>", "</t>")).isEqualTo("a");
    }

    @Test
    void between_staysFastOnAnOpenTagFollowedByLongSpace() {
        // the shape that makes `<title>\s*(.*?)\s*</title>` backtrack quadratically
        String hostile = "<title>" + " ".repeat(200_000);
        long start = System.nanoTime();
        assertThat(Markup.between(hostile, "<title>", "</title>")).isNull();
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(2_000);
    }
}
