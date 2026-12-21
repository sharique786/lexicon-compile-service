package com.db.macs3.ecomms.spectre.service;

import com.db.macs3.ecomms.spectre.hyperscan.HyperscanCompiler;
import com.db.macs3.ecomms.spectre.model.CompileResponse;
import com.db.macs3.ecomms.spectre.model.TermCompilationResult;
import com.db.macs3.ecomms.spectre.model.TermType;
import com.db.macs3.ecomms.spectre.validation.TermDescriptionValidator;
import com.db.macs3.ecomms.spectre.model.TypedCompileRequest;
import com.db.macs3.ecomms.spectre.translator.TermSyntaxTranslator;
import com.db.macs3.ecomms.spectre.translator.TranslationResult;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * Core compilation service behind {@code POST /compile} and {@code POST /compile/csv}, and the
 * Natural-Language term pipeline reused by {@code /compile/bundle}.
 *
 * <p>Per term: {@link TermSyntaxTranslator#translate} turns the operator-language description into
 * Hyperscan-validated pattern(s) and flags (it already validated them against real Hyperscan), and the
 * outcome becomes a {@link TermCompilationResult}. The request's {@link TypedCompileRequest#getRequestType()}
 * is honoured: a {@code "Regex"} request compiles every term as a raw PCRE pattern ({@link #compileRegexTerm}),
 * exactly as {@code /compile/bundle} does. Both types share the same initial validation
 * ({@link TermDescriptionValidator}).
 *
 * <p>Translation warnings (fallback to leaves, clamped gaps, skipped whole-word matching, ...) are
 * logged, not returned: the response carries no {@code warnings} field.
 *
 * <p>Stateless; safe for concurrent virtual-thread requests.
 */
@Service
public class LexiconCompileService {

    private static final Logger log = LoggerFactory.getLogger(LexiconCompileService.class);

    private final TermSyntaxTranslator translator;
    private final HyperscanCompiler compiler;
    private final Counter passCounter;
    private final Counter failCounter;

    public LexiconCompileService(TermSyntaxTranslator translator,
                                 HyperscanCompiler compiler,
                                 MeterRegistry meterRegistry) {
        this.translator = translator;
        this.compiler = compiler;
        this.passCounter = meterRegistry.counter("lexicon.compile.pass");
        this.failCounter = meterRegistry.counter("lexicon.compile.failed");
    }

    /**
     * Compiles every term in the request and summarises the outcome. HTTP 200 is returned for any
     * structurally valid request even when individual terms fail; each term's {@code compilationStatus}
     * carries the detail.
     *
     * @param request a validated compile request
     */
    public CompileResponse compile(TypedCompileRequest request) {
        long startMs = System.currentTimeMillis();
        TermType requestType = request.getRequestType() == null
                ? TermType.NATURAL_LANGUAGE : request.getRequestType();
        log.info("Compiling {} {} term(s) for rule '{}'",
                request.getTerms().size(), requestType.jsonValue(), request.getLexiconRuleName());

        List<TermCompilationResult> results = new ArrayList<>(request.getTerms().size());
        for (TypedCompileRequest.TermInput term : request.getTerms()) {
            TermCompilationResult result = compileTerm(term, requestType);
            results.add(result);
            if (result.isPass()) {
                passCounter.increment();
                log.debug("PASS  termId='{}' flags={}", term.termId(), result.hyperscanFlags());
            } else {
                failCounter.increment();
                log.warn("FAIL  termId='{}' translationError='{}' errorLog='{}'",
                        term.termId(), result.translationError(), result.errorLog());
            }
        }

        long elapsed = System.currentTimeMillis() - startMs;
        log.info("Compile done rule='{}': {}/{} PASS, {} FAILED, {}ms",
                request.getLexiconRuleName(),
                results.stream().filter(TermCompilationResult::isPass).count(),
                results.size(),
                results.stream().filter(TermCompilationResult::isFailed).count(),
                elapsed);

        return CompileResponse.of(
                request.getRequestId(), request.getLexiconRuleName(), results, elapsed,
                compiler.getHyperscanVersion());
    }

    /**
     * @return the engine identifier, always {@code "HYPERSCAN_NATIVE"}
     */
    public String getEngineMode() {
        return compiler.getEngineMode();
    }

    // ── Per-term pipeline ─────────────────────────────────────────────────────

    /**
     * Translates one term and builds its {@link TermCompilationResult}: PASS with its pattern(s), or FAILED
     * with the translator's message. Public so {@code LexiconCompileBundleService} reuses this exact
     * pipeline for Natural-Language terms, guaranteeing identical results across endpoints. An unexpected
     * exception during translation becomes a FAILED result rather than an error response.
     */
    public TermCompilationResult compileTerm(TypedCompileRequest.TermInput term) {
        return compileTerm(term, TermType.NATURAL_LANGUAGE);
    }

    /**
     * Compiles one term according to its request type: {@link TermType#REGEX} through
     * {@link #compileRegexTerm}, anything else (including null) through the Natural-Language translator.
     * Every endpoint ({@code /compile}, {@code /compile/csv}, {@code /compile/bundle}) goes through here,
     * so a term gets the same validation and result whichever endpoint it was sent to.
     */
    public TermCompilationResult compileTerm(TypedCompileRequest.TermInput term, TermType requestType) {
        return requestType == TermType.REGEX ? compileRegexTerm(term) : compileNaturalLanguageTerm(term);
    }

    /**
     * Compiles a Regex-type term. It first goes through the same initial validation and normalisation as a
     * Natural-Language term ({@link TermDescriptionValidator}: null/blank and U+FFFD rejected with the same
     * {@code translationError} message, then trim + NFC); the resulting pattern is otherwise used verbatim —
     * no translation, no {@code resolvedPatterns}, {@code requiresExclusionCheck} always false. Flags come from
     * the pattern's content ({@link HyperscanCompiler#regexTermFlags}) and the pattern is validated by real
     * Hyperscan; a rejection is FAILED with the Hyperscan message in {@code errorLog}. An unexpected exception
     * is a FAILED result too, as on the Natural-Language path.
     */
    public TermCompilationResult compileRegexTerm(TypedCompileRequest.TermInput term) {
        try {
            String pattern;
            switch (TermDescriptionValidator.validate(term.termDescription())) {
                case TermDescriptionValidator.Outcome.Invalid invalid -> {
                    return TermCompilationResult.failedTranslation(term, invalid.message());
                }
                case TermDescriptionValidator.Outcome.Valid valid -> pattern = valid.normalized();
            }
            int hyperscanFlags = HyperscanCompiler.regexTermFlags(pattern);
            HyperscanCompiler.ValidationResult validation = compiler.validate(pattern, hyperscanFlags);
            return validation.isPass()
                    ? TermCompilationResult.pass(term, List.of(pattern), hyperscanFlags)
                    : TermCompilationResult.failedHyperscan(
                    term, List.of(pattern), validation.errorMessage(), hyperscanFlags);
        } catch (Exception e) {
            log.error("Regex compilation threw exception for termId='{}': {}", term.termId(), e.getMessage(), e);
            return TermCompilationResult.failedTranslation(term, "Compilation threw exception: " + e.getMessage());
        }
    }

    private TermCompilationResult compileNaturalLanguageTerm(TypedCompileRequest.TermInput term) {
        TranslationResult translation;
        try {
            translation = translator.translate(term.termDescription());
        } catch (Exception e) {
            log.error("Translation threw exception for termId='{}': {}",
                    term.termId(), e.getMessage(), e);
            return TermCompilationResult.failedTranslation(term,
                    "Translation threw exception: " + e.getMessage());
        }

        return switch (translation) {
            case TranslationResult.Error err -> TermCompilationResult.failedTranslation(term, err.message());

            case TranslationResult.Success success -> {
                if (!success.warnings().isEmpty()) {
                    log.warn("termId='{}' compiled with {} warning(s), not included in the response body: {}",
                            term.termId(), success.warnings().size(), success.warnings());
                }
                yield TermCompilationResult.pass(
                        term, success.hsPatterns(), success.hsFlags(),
                        success.requiresExclusionCheck(), success.exclusionRegexs(),
                        success.resolvedPattern(),
                        success.patternFormulaTemplate(), success.exclusionFormulaTemplate(),
                        success.combinationLeaves());
            }
        };
    }
}
