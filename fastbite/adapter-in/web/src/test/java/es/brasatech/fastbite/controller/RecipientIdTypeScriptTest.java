package es.brasatech.fastbite.controller;

import es.brasatech.fastbite.domain.fiscal.RecipientIdType;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** The invoice forms preselect 02 for the same countries the server defaults to 02. */
class RecipientIdTypeScriptTest {

    @Test
    void theFormsKnowTheSameEuCountriesAsTheServer() throws IOException {
        String script;
        try (InputStream in = getClass().getResourceAsStream("/static/js/recipient-id-type.js")) {
            assertThat(in).isNotNull();
            script = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        Matcher list = Pattern.compile("const EU = new Set\\(\\[([^\\]]*)]\\)").matcher(script);
        assertThat(list.find()).as("the EU list in recipient-id-type.js").isTrue();
        Set<String> countries = new HashSet<>();
        Matcher code = Pattern.compile("'([A-Z]{2})'").matcher(list.group(1));
        while (code.find()) {
            countries.add(code.group(1));
        }

        assertThat(countries).isEqualTo(RecipientIdType.EU_COUNTRIES);
    }
}
