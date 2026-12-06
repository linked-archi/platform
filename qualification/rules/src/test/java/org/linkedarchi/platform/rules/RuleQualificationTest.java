package org.linkedarchi.platform.rules;

import static org.junit.jupiter.api.Assertions.*;
import static org.linkedarchi.platform.rules.RuleSupport.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.eclipse.rdf4j.model.*;
import org.eclipse.rdf4j.model.impl.LinkedHashModel;
import org.eclipse.rdf4j.model.vocabulary.*;
import org.eclipse.rdf4j.rio.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RuleQualificationTest {
    static final Properties observations = new Properties();
    static final String EX = "https://example.org/rules/";
    static final String CORE = "https://meta.linked.archi/core#";
    static final String TIME = "https://meta.linked.archi/time-framework/onto#";
    static final String PREFIX = """
        @prefix ex: <https://example.org/rules/> .
        @prefix sh: <http://www.w3.org/ns/shacl#> .
        @prefix xsd: <http://www.w3.org/2001/XMLSchema#> .
        @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
        """;
    static IRI ex(String local) { return VF.createIRI(EX + local); }
    static IRI prov(String local) { return VF.createIRI("http://www.w3.org/ns/prov#" + local); }
    static boolean reifies(Model model, IRI source, IRI predicate, IRI target) {
        return model.filter(null, RDF.REIFIES, null).objects().stream().anyMatch(value -> value instanceof TripleTerm term
                && term.getSubject().equals(source) && term.getPredicate().equals(predicate) && term.getObject().equals(target));
    }
    static Model ttl(String text) throws IOException { return Rio.parse(new StringReader(PREFIX + text), "", RDFFormat.TURTLE); }
    static Model asset(String path) throws IOException {
        try (var input = Files.newInputStream(Path.of(System.getenv("RULE_ASSETS")).resolve(path))) { return Rio.parse(input, "", RDFFormat.TURTLE); }
    }
    static String am(String version) { return "https://meta.linked.archi/archimate" + (version.equals("3.2") ? "3" : "4") + "/onto#"; }
    static String stem(String version) { return "modelingLanguages/archimate/" + version + "/" + (version.equals("3.2") ? "archimate3.2" : "archimate4"); }
    static String derivation(String version) { return am(version).replace("/onto#", "/derivation#"); }
    static Model pack(String version) throws IOException { return asset(stem(version) + "-derivation-rules.ttl"); }
    static Model ontology(String version) throws IOException {
        Model model = asset("core/core-onto.ttl"); model.addAll(asset(stem(version) + "-onto.ttl"));
        model.addAll(asset(stem(version) + "-relationship-tables.ttl")); return model;
    }
    static Model selected(Model pack, String... names) {
        Model result = new LinkedHashModel(pack);
        result.removeIf(s -> s.getPredicate().equals(sh("rule")) && Arrays.stream(names).noneMatch(name -> s.getObject().stringValue().endsWith("#" + name)));
        return result;
    }
    static Model rule(String construct) throws IOException {
        return ttl("ex:shape sh:targetNode ex:a ; sh:rule ex:rule . ex:rule a sh:SPARQLRule ; sh:construct \"\"\"" + construct + "\"\"\" .");
    }
    static String construct(String predicate) { return "CONSTRUCT { $this <" + EX + predicate + "> <" + EX + "b> } WHERE {}"; }
    static void error(String code, Runnable action) { assertEquals(code, assertThrows(CapabilityError.class, action::run).code); }
    @AfterAll static void evidence() throws IOException {
        try (var output = Files.newOutputStream(Path.of("build/qualification-observations.properties"))) { observations.store(output, "Synthetic qualification observations"); }
    }

    @ParameterizedTest(name = "{displayName}[{index}]") @ValueSource(strings = {"3.2", "4.0"})
    void allArchiMateConstructsPreflight(String version) throws Exception {
        assertEquals(21, BoundedRules.compile(pack(version)).size());
        observations.setProperty("archimate-" + version + ".compiledRules", "21");
    }

    @ParameterizedTest(name = "{displayName}[{index}]") @ValueSource(strings = {"3.2", "4.0"})
    void realSpecializationRulePreservesCertaintyProvenanceAndSource(String version) throws Exception {
        Model data = ontology(version);
        data.addAll(ttl("@prefix am: <" + am(version) + "> . ex:a a am:ApplicationComponent ; am:specializes ex:b . ex:b a am:ApplicationComponent ; am:specializes ex:c . ex:c a am:ApplicationComponent ."));
        Model original = new LinkedHashModel(data);
        Model rules = selected(pack(version), "Qualification", "DR1");
        var first = BoundedRules.run(data, rules, 8, 1000, true);
        assertTrue(first.converged());
        assertTrue(first.derived().contains(ex("a"), VF.createIRI(am(version) + "specializes"), ex("c")));
        assertTrue(first.derived().contains(null, VF.createIRI(derivation(version) + "derivationCertainty"), VF.createIRI(derivation(version) + "Valid")));
        // The rule is the plan of the activity that generated the derivation, not the activity.
        assertTrue(first.derived().filter(null, prov("wasGeneratedBy"), null).objects().stream().anyMatch(activity ->
                first.derived().filter((Resource) activity, prov("qualifiedAssociation"), null).objects().stream().anyMatch(association ->
                        first.derived().contains((Resource) association, prov("hadPlan"), VF.createIRI(derivation(version) + "DR1")))));
        assertEquals(2, first.derived().filter(null, prov("wasDerivedFrom"), null).objects().size());
        assertTrue(first.derived().filter(null, RDF.REIFIES, null).objects().stream().allMatch(value -> value instanceof TripleTerm));
        assertEquals(original, data);
        var bytes = new ByteArrayOutputStream();
        Rio.write(first.derived(), bytes, RDFFormat.TRIG);
        assertTrue(org.eclipse.rdf4j.model.util.Models.isomorphic(first.derived(),
                Rio.parse(new ByteArrayInputStream(bytes.toByteArray()), "", RDFFormat.TRIG)));
        assertEquals(first.derived(), BoundedRules.run(data, rules, 8, 1000, true).derived());
        Model withDerived = new LinkedHashModel(data); withDerived.addAll(first.derived());
        assertTrue(BoundedRules.run(withDerived, rules, 8, 1000, true).derived().isEmpty());
        observations.setProperty("archimate-" + version + ".specializationGenerated", "" + first.derived().size());
        observations.setProperty("archimate-" + version + ".specializationIterations", "" + first.iterations());
    }

    @ParameterizedTest(name = "{displayName}[{index}]") @ValueSource(strings = {"3.2", "4.0"})
    void potentialPremisesDoNotProduceValidClosure(String version) throws Exception {
        Model data = ontology(version);
        String d = derivation(version);
        data.addAll(ttl("""
                @prefix am: <%s> . @prefix arch: <%s> . @prefix d: <%s> . @prefix rdf: <%s> .
                ex:a a am:ApplicationComponent .
                ex:b a am:ApplicationComponent ; am:specializes ex:c . ex:c a am:ApplicationComponent .
                ex:premise a am:Specialization ; arch:source ex:a ; arch:target ex:b ; d:derivationCertainty d:Potential ;
                    rdf:reifies <<( ex:a am:specializes ex:b )>> .
                """.formatted(am(version), CORE, d, RDF.NAMESPACE)));
        Model rules = selected(pack(version), "Qualification", "DR1");
        IRI specializes = VF.createIRI(am(version) + "specializes");
        assertFalse(BoundedRules.run(data, rules, 8, 1000, true).derived().contains(ex("a"), specializes, ex("c")));
        // Confirmed: its triple asserted, with the qualified predicate leading to it, it is a premise.
        data.addAll(ttl("@prefix am: <" + am(version) + "> . ex:a am:specializes ex:b ; am:qualifiedSpecialization ex:premise ."));
        assertTrue(BoundedRules.run(data, rules, 8, 1000, true).derived().contains(ex("a"), specializes, ex("c")));
    }

    @ParameterizedTest(name = "{displayName}[{index}]") @ValueSource(strings = {"3.2", "4.0"})
    void potentialRuleRequiresTablesAndLabelsItsOutput(String version) throws Exception {
        Model data = ontology(version);
        data.addAll(ttl("@prefix am: <" + am(version) + "> . ex:a a am:ApplicationComponent ; am:specializes ex:b . ex:b a am:ApplicationComponent ; am:serves ex:c . ex:c a am:ApplicationComponent ."));
        Model rules = selected(pack(version), "Qualification", "PDR1");
        var result = BoundedRules.run(data, rules, 8, 1000, true);
        IRI serves = VF.createIRI(am(version) + "serves");
        // A proposition: the resource reifies the triple without asserting it.
        assertTrue(reifies(result.derived(), ex("a"), serves, ex("c")));
        assertFalse(result.derived().contains(ex("a"), serves, ex("c")));
        assertTrue(result.derived().contains(null, VF.createIRI(derivation(version) + "derivationCertainty"), VF.createIRI(derivation(version) + "Potential")));
        data.removeIf(statement -> statement.getPredicate().stringValue().endsWith("#permittedBy"));
        assertFalse(reifies(BoundedRules.run(data, rules, 8, 1000, true).derived(), ex("a"), serves, ex("c")));
    }

    @Test void thisBindingAndDuplicateOutputAreStable() throws Exception {
        Model rules = rule(construct("derived"));
        var result = BoundedRules.run(ttl("ex:a ex:source ex:b ."), rules, 4, 5, true);
        assertEquals(1, result.derived().size()); assertEquals(2, result.iterations());
        assertTrue(result.derived().contains(ex("a"), ex("derived"), ex("b")));
    }
    @Test void onePassDoesNotClaimFixpoint() throws Exception {
        var result = BoundedRules.run(ttl(""), rule(construct("derived")), 1, 5, false);
        assertEquals(1, result.derived().size()); assertFalse(result.converged());
    }
    @Test void unsupportedConditionsStopPreflight() throws Exception {
        Model rules = rule(construct("derived")); rules.add(ex("rule"), sh("condition"), ex("condition"));
        error("RULE_FEATURE_NOT_QUALIFIED", () -> BoundedRules.run(new LinkedHashModel(), rules, 3, 10, true));
    }
    @Test void remoteServiceStopsPreflight() throws Exception {
        Model rules = rule("CONSTRUCT { $this <urn:p> ?o } WHERE { SERVICE <http://127.0.0.1:1/> { $this <urn:p> ?o } }");
        error("RULE_SERVICE_FORBIDDEN", () -> BoundedRules.run(new LinkedHashModel(), rules, 3, 10, true));
    }
    @Test void describeIsNotAConstructRule() throws Exception {
        Model rules = rule("DESCRIBE <https://example.org/rules/a>");
        error("RULE_QUERY_FORM", () -> BoundedRules.run(new LinkedHashModel(), rules, 3, 10, true));
    }
    @Test void callerDatasetStopsPreflight() throws Exception {
        Model rules = rule("CONSTRUCT { $this <urn:p> ?o } FROM <urn:foreign> WHERE { $this <urn:p> ?o }");
        error("RULE_DATASET_OVERRIDE", () -> BoundedRules.run(new LinkedHashModel(), rules, 3, 10, true));
    }
    @Test void blankNodeGenerationStopsPreflight() throws Exception {
        Model rules = rule("CONSTRUCT { [] <urn:p> $this } WHERE {}");
        error("RULE_NONDETERMINISTIC_TERM", () -> BoundedRules.run(new LinkedHashModel(), rules, 3, 10, true));
    }
    @Test void namedInputIsNeverImplicitlyMerged() throws Exception {
        Model data = new LinkedHashModel(); data.add(ex("a"), ex("p"), ex("b"), ex("foreign"));
        Model rules = rule(construct("derived"));
        error("RULE_INPUT_SCOPE", () -> BoundedRules.run(data, rules, 3, 10, true));
    }
    @Test void growingRuleHasAnIterationBoundary() throws Exception {
        Model rules = rule("CONSTRUCT { $this <urn:count> ?next } WHERE { $this <urn:count> ?n . BIND(?n + 1 AS ?next) }");
        Model data = ttl("ex:a <urn:count> 0 .");
        error("RULE_ITERATION_LIMIT", () -> BoundedRules.run(data, rules, 3, 100, true));
        assertEquals(1, data.size());
    }
    @Test void explicitTargetNodesRespectTheTargetLimit() throws Exception {
        Model rules = rule(construct("derived"));
        for (int index = 0; index < 1001; index++) rules.add(ex("shape"), sh("targetNode"), ex("target" + index));
        error("RULE_TARGET_LIMIT", () -> BoundedRules.run(new LinkedHashModel(), rules, 3, 10000, true));
    }
    @Test void generatedLimitDoesNotReturnPartialOutput() throws Exception {
        Model rules = rule("CONSTRUCT { $this <urn:p> ?n } WHERE { VALUES ?n { 1 2 3 } }");
        error("RULE_GENERATED_LIMIT", () -> BoundedRules.run(new LinkedHashModel(), rules, 3, 2, true));
    }
    @Test void explicitOrderResolvesDependencyAndEqualOrderDoesNot() throws Exception {
        String definitions = """
                ex:first sh:targetNode ex:a ; sh:order 0 ; sh:rule ex:firstRule .
                ex:firstRule a sh:SPARQLRule ; sh:construct "CONSTRUCT { $this <urn:previous> <urn:old> } WHERE {}" .
                ex:second sh:targetNode ex:a ; sh:order 1 ; sh:rule ex:secondRule .
                ex:secondRule a sh:SPARQLRule ; sh:construct "CONSTRUCT { $this <urn:movement> ?m } WHERE { $this <urn:seed> <urn:ready> . OPTIONAL { $this <urn:previous> ?p } BIND(IF(BOUND(?p), <urn:changed>, <urn:new>) AS ?m) FILTER NOT EXISTS { $this <urn:movement> ?existing } }" .
                """;
        Model ordered = ttl(definitions);
        assertTrue(BoundedRules.run(ttl("ex:a <urn:seed> <urn:ready> ."), ordered, 5, 20, true).derived().contains(ex("a"), VF.createIRI("urn:movement"), VF.createIRI("urn:changed")));
        ordered.remove(ex("second"), sh("order"), null);
        var equal = BoundedRules.run(ttl("ex:a <urn:seed> <urn:ready> ."), ordered, 5, 20, true);
        assertTrue(equal.derived().contains(ex("a"), VF.createIRI("urn:movement"), VF.createIRI("urn:new")), equal.derived().toString());
    }
    @Test void timePackHasExplicitSyntaxAndOrderingGates() throws Exception {
        Model rules = asset("frameworks/TIME/time-derivation.ttl");
        assertEquals(2, rules.filter(null, sh("rule"), null).size());
        assertTrue(rules.filter(null, sh("order"), null).isEmpty());
        error("LEGACY_RDF_STAR_NOT_QUALIFIED", () -> BoundedRules.compile(rules));
        observations.setProperty("time.derivation", "gated-legacy-rdf-star-and-missing-dependent-rule-order");
    }

    @Test void validationCorePositiveNegativeAndNoTargetsAreDistinct() throws Exception {
        Model shapes = ttl("ex:shape a sh:NodeShape ; sh:targetClass ex:Thing ; sh:property [ sh:path ex:label ; sh:minCount 1 ; sh:datatype xsd:string ] .");
        assertEquals("conforms", QualifiedValidation.validate(ttl("ex:a a ex:Thing ; ex:label \"A\" ."), shapes).verdict());
        var failed = QualifiedValidation.validate(ttl("ex:a a ex:Thing ."), shapes);
        assertEquals("nonconforms", failed.verdict()); assertEquals(1, failed.focusNodes());
        assertTrue(failed.report().contains(null, sh("focusNode"), ex("a")));
        assertEquals("no-targets", QualifiedValidation.validate(ttl("ex:a a ex:Unrelated ."), shapes).verdict());
    }
    @Test void subclassAndPredicateTargetsHaveMeasuredCoverage() throws Exception {
        Model data = ttl("ex:Child rdfs:subClassOf ex:Parent . ex:a a ex:Child ; ex:link ex:b .");
        Model shapes = ttl("ex:class a sh:NodeShape ; sh:targetClass ex:Parent . ex:subjects a sh:NodeShape ; sh:targetSubjectsOf ex:link . ex:objects a sh:NodeShape ; sh:targetObjectsOf ex:link .");
        var result = QualifiedValidation.validate(data, shapes);
        assertEquals("conforms", result.verdict()); assertEquals(3, result.targetedShapes()); assertEquals(2, result.focusNodes());
    }
    @Test void warningSeverityIsPreservedSeparatelyFromPublicationPolicy() throws Exception {
        Model shapes = ttl("ex:shape a sh:NodeShape ; sh:targetNode ex:a ; sh:property [ sh:path ex:label ; sh:minCount 1 ; sh:severity sh:Warning ] .");
        var result = QualifiedValidation.validate(ttl("ex:a ex:seed ex:b ."), shapes);
        assertEquals("nonconforms", result.verdict());
        assertTrue(result.report().contains(null, sh("resultSeverity"), sh("Warning")));
    }
    @Test void deactivatedShapeDoesNotCountAsCoverage() throws Exception {
        Model shapes = ttl("ex:shape a sh:NodeShape ; sh:targetClass ex:Thing ; sh:deactivated true ; sh:property [ sh:path ex:label ; sh:minCount 1 ] .");
        var result = QualifiedValidation.validate(ttl("ex:a a ex:Thing ."), shapes);
        assertEquals("no-targets", result.verdict()); assertEquals(0, result.focusNodes());
    }
    @Test void customFunctionIsRejectedBeforeEvaluation() throws Exception {
        Model rules = rule("CONSTRUCT { $this <urn:p> ?result } WHERE { BIND(<urn:custom:execute>() AS ?result) }");
        assertTrue(assertThrows(CapabilityError.class, () -> BoundedRules.run(ttl(""), rules, 2, 10, true)).code.startsWith("RULE_EXTENSION_FUNCTION"));
    }
    @Test void timeLegacyParserBehaviorIsRecordedWithoutEnablingIt() throws Exception {
        Model pack = asset("frameworks/TIME/time-derivation.ttl");
        int accepted = 0;
        for (var statement : pack.filter(null, sh("construct"), null)) {
            String text = prefixes(pack, statement.getSubject()) + statement.getObject().stringValue();
            try {
                assertInstanceOf(org.eclipse.rdf4j.query.parser.ParsedGraphQuery.class,
                        org.eclipse.rdf4j.query.parser.QueryParserUtil.parseQuery(org.eclipse.rdf4j.query.QueryLanguage.SPARQL, text, null));
                accepted++;
            } catch (org.eclipse.rdf4j.query.MalformedQueryException unsupported) { /* Captured as parser evidence, not execution support. */ }
        }
        observations.setProperty("time.legacyQueriesAcceptedByParser", Integer.toString(accepted));
    }

    @Test void unsupportedValidationFeatureIsNotConformance() throws Exception {
        Model shapes = ttl("ex:shape a sh:NodeShape ; sh:targetClass ex:Thing ; sh:js [ sh:jsFunctionName \"test\" ] .");
        error("VALIDATION_FEATURE_NOT_QUALIFIED", () -> QualifiedValidation.validate(new LinkedHashModel(), shapes));
    }
    @Test void sparqlConstraintFailureHasAReport() throws Exception {
        Model shapes = ttl("ex:shape a sh:NodeShape ; sh:targetNode ex:a ; sh:sparql [ sh:message \"Self link\" ; sh:select \"SELECT $this WHERE { $this <https://example.org/rules/link> $this }\" ] .");
        assertEquals("nonconforms", QualifiedValidation.validate(ttl("ex:a ex:link ex:a ."), shapes).verdict());
    }
    @Test void malformedQueryCannotBecomeNoTargets() throws Exception {
        Model shapes = ttl("ex:shape a sh:NodeShape ; sh:targetClass ex:Absent ; sh:sparql [ sh:select \"not sparql\" ] .");
        assertThrows(org.eclipse.rdf4j.query.MalformedQueryException.class, () -> QualifiedValidation.validate(new LinkedHashModel(), shapes));
    }

    @ParameterizedTest(name = "{displayName}[{index}]") @ValueSource(strings = {"3.2", "4.0"})
    void actualArchiMateElementShapesFindSelfComposition(String version) throws Exception {
        Model shapes = asset(stem(version) + "-element-shapes.ttl");
        Model good = ontology(version); good.addAll(ttl("@prefix am: <" + am(version) + "> . ex:a a am:ApplicationComponent ."));
        good.add(ex("a"), SKOS.PREF_LABEL, VF.createLiteral("Synthetic component", "en"));
        var clean = QualifiedValidation.validate(good, shapes);
        assertEquals("conforms", clean.verdict(), clean.report().toString()); assertTrue(clean.focusNodes() > 0);
        good.add(ex("a"), VF.createIRI(am(version) + "composedOf"), ex("a"));
        var bad = QualifiedValidation.validate(good, shapes);
        assertEquals("nonconforms", bad.verdict()); assertTrue(bad.report().contains(null, sh("focusNode"), ex("a")));
        observations.setProperty("archimate-" + version + ".elementShapes", "positive-and-self-composition-negative");
    }

    @ParameterizedTest(name = "{displayName}[{index}]") @ValueSource(strings = {"3.2", "4.0"})
    void actualArchiMateRelationshipShapesRejectWrongEndpointTypes(String version) throws Exception {
        Model shapes = asset(stem(version) + "-relationship-shapes.ttl");
        Model data = ontology(version); data.addAll(ttl("@prefix am: <" + am(version) + "> . @prefix arch: <" + CORE + "> . ex:rel a am:Specialization ; arch:source ex:a ; arch:target ex:b . ex:a a am:ApplicationComponent . ex:b a am:ApplicationComponent ."));
        assertEquals("conforms", QualifiedValidation.validate(data, shapes).verdict());
        data.remove(ex("b"), RDF.TYPE, null); data.add(ex("b"), RDF.TYPE, ex("Unrelated"));
        assertEquals("nonconforms", QualifiedValidation.validate(data, shapes).verdict());
        observations.setProperty("archimate-" + version + ".relationshipShapes", "positive-and-wrong-endpoint-negative");
    }
    @ParameterizedTest(name = "{displayName}[{index}]") @ValueSource(strings = {"3.2", "4.0"})
    void actualDerivationRestrictionsValidateDerivedRelationships(String version) throws Exception {
        Model pack = pack(version);
        Model shapes = new LinkedHashModel();
        Set<Resource> seen = new HashSet<>();
        var queue = new ArrayDeque<Resource>();
        queue.add(VF.createIRI(derivation(version) + "DerivationRestrictions"));
        while (!queue.isEmpty()) {
            Resource node = queue.remove(); if (!seen.add(node)) continue;
            for (var statement : pack.filter(node, null, null)) {
                shapes.add(statement);
                if (statement.getObject() instanceof Resource resource) queue.add(resource);
            }
        }
        Model data = ontology(version);
        data.addAll(ttl("@prefix am: <" + am(version) + "> . @prefix arch: <" + CORE + "> . @prefix d: <" + derivation(version) + "> . ex:rel a am:Specialization ; arch:source ex:a ; arch:target ex:b ; d:derivationCertainty d:Valid . ex:a a am:ApplicationComponent . ex:b a am:ApplicationComponent ."));
        var positive = QualifiedValidation.validate(data, shapes);
        assertEquals("conforms", positive.verdict()); assertEquals(1, positive.focusNodes());
        data.remove(ex("rel"), RDF.TYPE, null); data.add(ex("rel"), RDF.TYPE, VF.createIRI(am(version) + "Access"));
        var negative = QualifiedValidation.validate(data, shapes);
        assertEquals("nonconforms", negative.verdict());
        assertTrue(negative.report().contains(null, sh("focusNode"), ex("rel")));
        observations.setProperty("archimate-" + version + ".derivationRestrictions", "positive-and-invalid-access-negative");
    }

    @Test void actualTimeShapesValidateRequiredFieldsAndRanges() throws Exception {
        Model shapes = asset("frameworks/TIME/time-shapes.ttl");
        Model data = asset("frameworks/TIME/time-onto.ttl");
        data.addAll(ttl("""
                @prefix t: <%s> . @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
                ex:app a t:Application ; skos:prefLabel "Synthetic app" ; t:hasFitAssessment ex:assessment .
                ex:assessment a t:FitAssessment ; t:assessedApplication ex:app ; t:assessmentDate "2026-01-01"^^xsd:date ; t:timeDisposition t:Invest ; t:functionalFitScore 5 ; t:rationale "Synthetic qualification rationale" .
                """.formatted(TIME)));
        var clean = QualifiedValidation.validate(data, shapes);
        assertEquals("conforms", clean.verdict(), clean.report().toString());
        data.remove(ex("assessment"), VF.createIRI(TIME + "functionalFitScore"), null);
        data.add(ex("assessment"), VF.createIRI(TIME + "functionalFitScore"), VF.createLiteral(6));
        assertEquals("nonconforms", QualifiedValidation.validate(data, shapes).verdict());
        observations.setProperty("time.validation", "positive-and-out-of-range-negative");
    }
}
