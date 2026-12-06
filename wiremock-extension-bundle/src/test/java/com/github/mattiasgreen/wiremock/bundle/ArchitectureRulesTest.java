package com.github.mattiasgreen.wiremock.bundle;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.fields;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noMethods;
import static com.tngtech.archunit.library.freeze.FreezingArchRule.freeze;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaField;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Multi-module ArchUnit guardrail suite enforcing DMMF + FCIS + Humble Shell boundaries,
 * module isolation, Glossary ubiquitous language, and Secret/Pii confidentiality.
 *
 * <p>Brownfield rules use {@code FreezingArchRule.freeze(...)} so pre-existing legacy debt
 * is frozen in {@code src/test/resources/archunit_store} while all new/modified code is
 * 100% compliant from Day 1.
 */
@AnalyzeClasses(packages = "com.github.mattiasgreen.wiremock", importOptions = ImportOption.DoNotIncludeTests.class)
public class ArchitectureRulesTest {

    private static final String[] PURE_CORE_PACKAGES = {
        "..core..", "..stateful.ast..", "..stateful.engine..", "..netem.model..", "..netem.matcher.."
    };

    private static final Pattern AVOID_LINE = Pattern.compile("(?m)^-\\s+\\*\\*Avoid:\\*\\*\\s*(.+)$");
    private static final List<String> SENSITIVE_FIELD_TOKENS =
            List.of("secret", "password", "passwd", "apikey", "token", "ssn", "email");

    // 1. Module & Bounded Context Isolation
    @ArchTest
    static final ArchRule extensionModulesNeverDependOnBundle = noClasses()
            .that()
            .resideOutsideOfPackage("..bundle..")
            .should()
            .dependOnClassesThat()
            .resideInAPackage("..bundle..");

    @ArchTest
    static final ArchRule coreExtensionsNeverDependOnUiOrCasual = noClasses()
            .that()
            .resideInAnyPackage("..logging..", "..openapi..", "..stateful..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage("..ui..", "..casual..", "..netem..");

    @ArchTest
    static final ArchRule otelNeverDependsOnUiOrCasual = noClasses()
            .that()
            .resideInAPackage("..otel..")
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage("..ui..", "..casual..");

    // 2. FCIS Pure Core Isolation (ratcheted via FreezingArchRule)
    @ArchTest
    static final ArchRule pureCoreHasZeroForbiddenIoOrFrameworkDependencies = freeze(noClasses()
            .that()
            .resideInAnyPackage(PURE_CORE_PACKAGES)
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(
                    "java.io..",
                    "java.net..",
                    "java.nio.channels..",
                    "java.nio.file..",
                    "java.util.logging..",
                    "org.slf4j..",
                    "com.github.tomakehurst.wiremock..",
                    "io.netty..")
            .allowEmptyShould(true));

    @ArchTest
    static final ArchRule pureCoreNeverCallsAmbientClocksOrEnv = freeze(noClasses()
            .that()
            .resideInAnyPackage(PURE_CORE_PACKAGES)
            .should()
            .callMethod(Instant.class, "now")
            .orShould()
            .callMethod(System.class, "currentTimeMillis")
            .orShould()
            .callMethod(System.class, "nanoTime")
            .orShould()
            .callMethod(System.class, "getenv")
            .orShould()
            .callMethod(System.class, "getenv", String.class)
            .orShould()
            .callMethod(Math.class, "random")
            .allowEmptyShould(true));

    @ArchTest
    static final ArchRule pureCoreMethodsAvoidOptionalParameters = freeze(noMethods()
            .that()
            .areDeclaredInClassesThat()
            .resideInAnyPackage(PURE_CORE_PACKAGES)
            .should()
            .haveRawParameterTypes(Optional.class)
            .allowEmptyShould(true));

    // 3. Type-Level Confidentiality (Secret<T> / Pii<T>)
    @ArchTest
    static final ArchRule sensitiveCoreFieldsMustUseSecretOrPii = freeze(fields().that()
            .areDeclaredInClassesThat()
            .resideInAnyPackage(PURE_CORE_PACKAGES)
            .and()
            .doNotHaveModifier(JavaModifier.SYNTHETIC)
            .should(new ArchCondition<JavaField>("wrap sensitive fields in Secret<T> or Pii<T>") {
                @Override
                public void check(JavaField field, ConditionEvents events) {
                    String ownerSimple = field.getOwner().getSimpleName();
                    if ("Secret".equals(ownerSimple) || "Pii".equals(ownerSimple)) {
                        return;
                    }
                    String lower = field.getName().toLowerCase(Locale.ROOT);
                    boolean looksSensitive = SENSITIVE_FIELD_TOKENS.stream().anyMatch(lower::contains);
                    String typeSimple = field.getRawType().getSimpleName();
                    if (looksSensitive && !"Secret".equals(typeSimple) && !"Pii".equals(typeSimple)) {
                        events.add(SimpleConditionEvent.violated(
                                field,
                                field.getFullName() + " looks sensitive and must be wrapped in Secret<T> or Pii<T>"));
                    }
                }
            })
            .allowEmptyShould(true));

    @ArchTest
    static final ArchRule loggingAndDiagnosticsNeverRevealSecrets = noClasses()
            .that()
            .resideInAnyPackage("..logging..", "..diagnostics..")
            .should()
            .callMethodWhere(
                    new com.tngtech.archunit.base.DescribedPredicate<com.tngtech.archunit.core.domain.JavaCall<?>>(
                            "call Secret.reveal()") {
                        @Override
                        public boolean test(com.tngtech.archunit.core.domain.JavaCall<?> call) {
                            return "reveal".equals(call.getTarget().getName())
                                    && "Secret"
                                            .equals(call.getTarget().getOwner().getSimpleName());
                        }
                    })
            .allowEmptyShould(true);

    // 4. Ubiquitous Language: public type names must not use banned GLOSSARY.md synonyms
    @ArchTest
    static void publicTypesAvoidBannedGlossarySynonyms(JavaClasses classes) throws IOException {
        Path glossary = Path.of("../GLOSSARY.md");
        if (!Files.isRegularFile(glossary)) {
            glossary = Path.of("GLOSSARY.md");
        }
        Set<String> banned = loadBannedGlossaryTerms(glossary);
        if (banned.isEmpty()) {
            return;
        }
        ArchRule rule = classes()
                .that()
                .arePublic()
                .should(new ArchCondition<>("not use banned GLOSSARY.md synonyms " + banned) {
                    @Override
                    public void check(JavaClass javaClass, ConditionEvents events) {
                        String simpleName = javaClass.getSimpleName();
                        for (String term : banned) {
                            if (simpleName.contains(term)) {
                                events.add(SimpleConditionEvent.violated(
                                        javaClass, simpleName + " uses banned GLOSSARY.md synonym '" + term + "'"));
                            }
                        }
                    }
                });
        rule.check(classes);
    }

    private static Set<String> loadBannedGlossaryTerms(Path glossaryPath) throws IOException {
        if (!Files.isRegularFile(glossaryPath)) {
            return Set.of();
        }
        String content = Files.readString(glossaryPath, StandardCharsets.UTF_8);
        Set<String> banned = new HashSet<>();
        Matcher matcher = AVOID_LINE.matcher(content);
        while (matcher.find()) {
            for (String raw : matcher.group(1).split(",")) {
                String cleaned = raw.replace("`", "").trim();
                if (!cleaned.isEmpty() && !cleaned.startsWith("<")) {
                    banned.add(cleaned);
                }
            }
        }
        return banned;
    }
}
