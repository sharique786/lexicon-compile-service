package com.db.macs3.ecomms.spectre.validation;

import com.ibm.icu.text.Normalizer2;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The initial validation and normalisation every lexicon term goes through before it is compiled, whatever
 * its {@code requestType}. {@code TermSyntaxTranslator} (Natural Language) and
 * {@code LexiconCompileBundleService#compileRegexTerm} (Regex) both start here, so a term that one request
 * type rejects up front is rejected by the other with the same message.
 *
 * <p>Checks, in order:
 * <ol>
 *   <li>null or blank → rejected;</li>
 *   <li>a U+FFFD replacement character → rejected: the term was mis-encoded before it arrived (a client or CSV
 *       saved in a legacy code page) and would compile to a PASS that can never match real text.</li>
 * </ol>
 * Then normalised: leading/trailing whitespace trimmed and Unicode NFC applied (ICU4J), so a decomposed
 * {@code e + U+0301} in the term matches the composed {@code é} that real text almost always carries.
 *
 * <p>Newline/tab stripping happens even earlier, in {@code TypedCompileRequest.TermInput}'s constructor, for
 * both types alike. Anything type-specific (operator-language parsing, CSV {@code ""} unescaping, Hyperscan
 * syntax validation) comes after this step.
 */
public final class TermDescriptionValidator {

    private static final Logger log = LoggerFactory.getLogger(TermDescriptionValidator.class);

    private TermDescriptionValidator() {
    }

    /** The outcome of {@link #validate}. */
    public sealed interface Outcome {
        /** @param normalized the trimmed, NFC-normalised term description to compile */
        record Valid(String normalized) implements Outcome {
        }

        /** @param message an actionable explanation, reported as the term's {@code translationError} */
        record Invalid(String message) implements Outcome {
        }
    }

    /**
     * Validates and normalises one raw term description; see the class Javadoc.
     *
     * @param rawDescription the {@code termDescription} from the request
     * @return {@link Outcome.Valid} with the normalised text, or {@link Outcome.Invalid} with the reason
     */
    public static Outcome validate(String rawDescription) {
        if (rawDescription == null || rawDescription.isBlank()) {
            return new Outcome.Invalid("Term description is null or blank");
        }
        if (rawDescription.indexOf('\uFFFD') >= 0) {
            return new Outcome.Invalid("Term contains the Unicode replacement character U+FFFD, "
                    + "meaning it was mis-encoded before reaching this service. Re-send the request as "
                    + "UTF-8 (JSON body with 'Content-Type: application/json; charset=UTF-8', CSV saved "
                    + "as UTF-8). Term: '" + rawDescription + "'");
        }
        return new Outcome.Valid(normalize(rawDescription));
    }

    private static String normalize(String raw) {
        String text = raw.trim();
        try {
            text = Normalizer2.getNFCInstance().normalize(text);
        } catch (Exception e) {
            log.debug("ICU4J normalisation skipped: {}", e.getMessage());
        }
        return text;
    }
}
