package es.xan.servantv3.brain.nlp;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class RuleUtilsTest {

    @Test
    public void restOfMessageAfter_returnsEverythingAfterTheTriggerWord() {
        String[] tokens = "telefono recuerda sacar la basura".split(" ");

        String result = RuleUtils.restOfMessageAfter("telefono", "teléfono").apply(tokens);

        assertEquals("recuerda sacar la basura", result);
    }

    @Test
    public void restOfMessageAfter_matchesCaseInsensitivelyAndAnyGivenAccentVariant() {
        String[] tokens = "quiero usar el Teléfono para avisar".split(" ");

        String result = RuleUtils.restOfMessageAfter("telefono", "teléfono").apply(tokens);

        assertEquals("para avisar", result);
    }

    @Test
    public void restOfMessageAfter_returnsEmptyWhenTriggerIsTheLastToken() {
        String[] tokens = "quiero usar el telefono".split(" ");

        String result = RuleUtils.restOfMessageAfter("telefono", "teléfono").apply(tokens);

        assertEquals("", result);
    }

    @Test
    public void restOfMessageAfter_returnsEmptyWhenTriggerIsNotFound() {
        String[] tokens = "hola mundo".split(" ");

        String result = RuleUtils.restOfMessageAfter("telefono", "teléfono").apply(tokens);

        assertEquals("", result);
    }
}
