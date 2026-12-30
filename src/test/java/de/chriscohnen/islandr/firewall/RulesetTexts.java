package de.chriscohnen.islandr.firewall;

/** Test helper for assertions on the generated ruleset. */
public final class RulesetTexts {

    private RulesetTexts() { }

    /**
     * The ruleset with the connection marks (ADR-0036) taken out of its grant rules, so a test
     * about who reaches what can name a rule as "... dport 22 accept". Without it a
     * {@code doesNotContain} on such a rule would pass whatever the builder wrote.
     */
    public static String withoutMarks(String rulesetText) {
        return rulesetText.replaceAll(" ct mark set 0x[0-9a-f]{8} accept comment ", " accept comment ");
    }
}
