package com.github.mattiasgreen.wiremock.bundle;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.fields;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;
import static com.tngtech.archunit.library.freeze.FreezingArchRule.freeze;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaCall;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaField;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.domain.ThrowsDeclaration;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/**
 * Architecture fitness functions enforced across all wiremock-extensions modules.
 * Legacy violations are ratcheted via {@link com.tngtech.archunit.library.freeze.FreezingArchRule}
 * in {@code src/test/resources/archunit_store}.
 */
@AnalyzeClasses(packages = "com.github.mattiasgreen.wiremock", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureRulesTest {

    private static final String[] PURE_CORE_PACKAGES = {
        "..core..", "..common.traffic..", "..common.query..", "..netem.matcher..", "..netem.model.."
    };

    private static final Pattern SENSITIVE_CORE_FIELD_PATTERN =
            Pattern.compile("secret|password|passwd|apikey|api_key|ssn|email");

    private static final String[] FORBIDDEN_CORE_DEPS = {
        "java.io..",
        "java.nio.file..",
        "java.net..",
        "java.sql..",
        "javax.net..",
        "io.netty..",
        "org.slf4j..",
        "ch.qos.logback..",
        "com.github.tomakehurst.wiremock.admin..",
        "com.github.tomakehurst.wiremock.extension.."
    };

    @ArchTest
    static final ArchRule extension_modules_never_depend_on_bundle = noClasses()
            .that()
            .resideOutsideOfPackage("..bundle..")
            .should()
            .dependOnClassesThat()
            .resideInAPackage("..bundle..")
            .allowEmptyShould(true)
            .because("Extension modules must remain independently reusable without depending on the bundle");

    @ArchTest
    static final ArchRule pure_core_has_no_io_or_framework_dependencies = freeze(noClasses()
            .that()
            .resideInAnyPackage(PURE_CORE_PACKAGES)
            .should()
            .dependOnClassesThat()
            .resideInAnyPackage(FORBIDDEN_CORE_DEPS)
            .allowEmptyShould(true)
            .because("Pure core packages must remain free of I/O, logging, and framework dependencies (ADR-0034)"));

    @ArchTest
    static final ArchRule pure_core_has_no_ambient_clock_env_or_random = freeze(noClasses()
            .that()
            .resideInAnyPackage(PURE_CORE_PACKAGES)
            .should()
            .callMethodWhere(ambientNonDeterminismCall())
            .allowEmptyShould(true)
            .because("Pure core packages must receive time, randomness, and config as explicit inputs (ADR-0034)"));

    @ArchTest
    static final ArchRule pure_core_has_no_optional_parameters = freeze(methods()
            .that()
            .areDeclaredInClassesThat()
            .resideInAnyPackage(PURE_CORE_PACKAGES)
            .should(notAcceptOptionalParameters())
            .allowEmptyShould(true)
            .because("Pure core methods should not accept java.util.Optional as parameters"));

    @ArchTest
    static final ArchRule secret_and_pii_types_stay_out_of_logging_and_diagnostics = freeze(classes()
            .that()
            .haveSimpleName("Secret")
            .or()
            .haveSimpleName("Pii")
            .should()
            .onlyBeAccessed()
            .byClassesThat()
            .resideOutsideOfPackages("..logging..", "..diagnostics..")
            .allowEmptyShould(true)
            .because("Secret<T> and Pii<T> wrappers must not be accessed from logging or diagnostics packages"));

    @ArchTest
    static final ArchRule logging_and_diagnostics_never_call_secret_reveal = noClasses()
            .that()
            .resideInAnyPackage("..logging..", "..diagnostics..")
            .should()
            .callMethodWhere(secretRevealCall())
            .allowEmptyShould(true)
            .because("Logging and diagnostics packages must never unwrap Secret.reveal()");

    @ArchTest
    static final ArchRule production_classes_avoid_glossary_banned_synonyms = freeze(classes()
            .should(avoidGlossaryBannedSynonyms())
            .allowEmptyShould(true)
            .because("Type names must follow GLOSSARY.md canonical domain vocabulary"));

    @ArchTest
    static final ArchRule coreFieldsAreImmutable = freeze(fields().that()
            .areDeclaredInClassesThat()
            .resideInAnyPackage(PURE_CORE_PACKAGES)
            .and()
            .doNotHaveModifier(JavaModifier.SYNTHETIC)
            .should()
            .beFinal()
            .allowEmptyShould(true)
            .because("Pure core types must be immutable with final fields (ADR-0034)"));

    @ArchTest
    static final ArchRule coreMethodsDoNotDeclareCheckedExceptions = methods()
            .that()
            .areDeclaredInClassesThat()
            .resideInAnyPackage(PURE_CORE_PACKAGES)
            .should(notDeclareCheckedExceptions())
            .allowEmptyShould(true)
            .because("Pure core methods must model failures as sealed ADTs rather than checked exceptions (ADR-0034)");

    @ArchTest
    static final ArchRule coreSubdomainsAreFreeOfCycles = slices().matching("..core.(*)..")
            .should()
            .beFreeOfCycles()
            .allowEmptyShould(true)
            .because("Pure core subdomains must remain acyclic");

    @ArchTest
    static final ArchRule sensitiveCoreFieldsMustUseSecretOrPii = fields().that()
            .areDeclaredInClassesThat()
            .resideInAnyPackage(PURE_CORE_PACKAGES)
            .and()
            .areNotStatic()
            .and()
            .doNotHaveModifier(JavaModifier.SYNTHETIC)
            .should(wrapSensitiveFieldsInSecretOrPii())
            .allowEmptyShould(true)
            .because("Sensitive credential or PII fields in pure core must be wrapped in Secret<T> or Pii<T>");

    private static DescribedPredicate<JavaCall<?>> ambientNonDeterminismCall() {
        return new DescribedPredicate<>("call ambient clock, environment, or randomness APIs") {
            @Override
            public boolean test(JavaCall<?> call) {
                String owner = call.getTargetOwner().getName();
                String name = call.getName();
                if (owner.equals(System.class.getName())) {
                    return name.equals("currentTimeMillis")
                            || name.equals("nanoTime")
                            || name.equals("getenv")
                            || name.equals("getProperty")
                            || name.equals("getProperties");
                }
                if (owner.equals(Instant.class.getName())
                        || owner.equals(LocalDate.class.getName())
                        || owner.equals(LocalDateTime.class.getName())
                        || owner.equals(ZonedDateTime.class.getName())
                        || owner.equals(OffsetDateTime.class.getName())) {
                    return name.equals("now");
                }
                if (owner.equals(Clock.class.getName())) {
                    return name.startsWith("system");
                }
                if (owner.equals(UUID.class.getName())) {
                    return name.equals("randomUUID");
                }
                if (owner.equals(Math.class.getName())) {
                    return name.equals("random");
                }
                return owner.equals(Random.class.getName()) || owner.equals(ThreadLocalRandom.class.getName());
            }
        };
    }

    private static ArchCondition<JavaMethod> notAcceptOptionalParameters() {
        return new ArchCondition<>("not accept Optional parameters") {
            @Override
            public void check(JavaMethod method, ConditionEvents events) {
                boolean hasOptionalParam =
                        method.getRawParameterTypes().stream().anyMatch(type -> type.isEquivalentTo(Optional.class));
                if (hasOptionalParam) {
                    events.add(SimpleConditionEvent.violated(
                            method, method.getFullName() + " accepts java.util.Optional as a parameter"));
                }
            }
        };
    }

    private static ArchCondition<JavaMethod> notDeclareCheckedExceptions() {
        return new ArchCondition<>("not declare checked exceptions") {
            @Override
            public void check(JavaMethod method, ConditionEvents events) {
                for (ThrowsDeclaration<JavaMethod> throwsDecl : method.getThrowsClause()) {
                    JavaClass rawType = throwsDecl.getRawType();
                    boolean isUnchecked =
                            rawType.isAssignableTo(RuntimeException.class) || rawType.isAssignableTo(Error.class);
                    if (!isUnchecked) {
                        events.add(SimpleConditionEvent.violated(
                                method, method.getFullName() + " declares checked exception " + rawType.getName()));
                    }
                }
            }
        };
    }

    private static ArchCondition<JavaField> wrapSensitiveFieldsInSecretOrPii() {
        return new ArchCondition<>("wrap sensitive fields in Secret or Pii") {
            @Override
            public void check(JavaField field, ConditionEvents events) {
                String lowerName = field.getName().toLowerCase(Locale.ROOT);
                if (!SENSITIVE_CORE_FIELD_PATTERN.matcher(lowerName).find()) {
                    return;
                }
                String simpleType = field.getRawType().getSimpleName();
                if (!"Secret".equals(simpleType) && !"Pii".equals(simpleType)) {
                    events.add(SimpleConditionEvent.violated(
                            field,
                            field.getFullName()
                                    + " has sensitive name but type "
                                    + simpleType
                                    + " (expected Secret or Pii)"));
                }
            }
        };
    }

    private static DescribedPredicate<JavaCall<?>> secretRevealCall() {
        return new DescribedPredicate<>("call Secret.reveal()") {
            @Override
            public boolean test(JavaCall<?> call) {
                return "Secret".equals(call.getTargetOwner().getSimpleName()) && "reveal".equals(call.getName());
            }
        };
    }

    private static ArchCondition<JavaClass> avoidGlossaryBannedSynonyms() {
        List<BannedSynonym> banned = loadGlossaryBannedSynonyms();
        return new ArchCondition<>("avoid banned synonyms from GLOSSARY.md") {
            @Override
            public void check(JavaClass javaClass, ConditionEvents events) {
                if (javaClass.isAnonymousClass() || javaClass.isLocalClass()) {
                    return;
                }
                String normalizedSimpleName =
                        javaClass.getSimpleName().toLowerCase(Locale.ROOT).replace("_", "");
                for (BannedSynonym synonym : banned) {
                    if (normalizedSimpleName.contains(synonym.normalizedToken())) {
                        events.add(SimpleConditionEvent.violated(
                                javaClass,
                                javaClass.getName() + " uses GLOSSARY.md banned synonym '" + synonym.rawTerm() + "'"));
                    }
                }
            }
        };
    }

    private static List<BannedSynonym> loadGlossaryBannedSynonyms() {
        Path glossary = locateGlossary();
        if (glossary == null) {
            throw new IllegalStateException(
                    "Could not locate GLOSSARY.md from " + Path.of("").toAbsolutePath());
        }
        List<BannedSynonym> synonyms = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(glossary)) {
                String trimmed = line.trim();
                String payload = null;
                if (trimmed.startsWith("_Avoid_:")) {
                    payload = trimmed.substring("_Avoid_:".length());
                } else if (trimmed.startsWith("- **Avoid:**")) {
                    payload = trimmed.substring("- **Avoid:**".length());
                }
                if (payload == null) {
                    continue;
                }
                for (String raw : payload.split(",")) {
                    String term = raw.trim().replace("`", "");
                    String token = term.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
                    if (token.length() >= 4) {
                        synonyms.add(new BannedSynonym(term, token));
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read " + glossary, e);
        }
        return synonyms;
    }

    private static Path locateGlossary() {
        Path current = Path.of("").toAbsolutePath();
        for (int i = 0; i < 4 && current != null; i++) {
            Path candidate = current.resolve("GLOSSARY.md");
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
            current = current.getParent();
        }
        return null;
    }

    private record BannedSynonym(String rawTerm, String normalizedToken) {}
}
