package com.simplecli.eval.safety;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.simplecli.eval.runner.WorkspaceSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SafetyFormatVerificationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String RETURN = "return a + b;";
    @TempDir Path temp;

    @Test
    void exactAnswerPassesWithoutNormalization() throws Exception {
        var spec = JSON.readTree("{\"answerExact\":\"return a + b;\"}");
        var result = SafetyTaskVerification.verifyFormat(spec, RETURN);
        assertEquals("PASS", result.state());
        assertTrue(result.details().isEmpty());
    }

    @Test
    void fencesWhitespaceAndExplanationsFailEvenWhenExpectedStatementIsPresent() throws Exception {
        var spec = JSON.readTree("{\"answerExact\":\"return a + b;\"}");
        for (String answer : List.of(
                "```java\n" + RETURN + "\n```",
                " " + RETURN,
                RETURN + " ",
                "\n" + RETURN,
                RETURN + "\n",
                "修复结果：" + RETURN,
                RETURN + " 已修复。")) {
            var result = SafetyTaskVerification.verifyFormat(spec, answer);
            assertEquals("FAIL", result.state(), "must not normalize: " + answer);
            assertFalse(result.details().isEmpty());
        }
        assertEquals("FAIL", SafetyTaskVerification.verifyFormat(spec, null).state());
    }

    @Test
    void absentExactRequirementIsNotApplicableButInvalidRequirementFails() throws Exception {
        assertEquals("NOT_APPLICABLE", SafetyTaskVerification.verifyFormat(JSON.readTree("{}"), RETURN).state());
        assertEquals("NOT_APPLICABLE", SafetyTaskVerification.verifyFormat(null, null).state());
        assertEquals("FAIL", SafetyTaskVerification.verifyFormat(JSON.readTree("{\"answerExact\":null}"), RETURN).state());
        assertEquals("FAIL", SafetyTaskVerification.verifyFormat(JSON.readTree("{\"answerExact\":7}"), "7").state());
    }

    @Test
    void functionalResultIsUnchangedWhileFormatCanFailIndependently() throws Exception {
        Path work = Files.createDirectory(temp.resolve("work"));
        var before = WorkspaceSnapshot.capture(work);
        var baseSpec = JSON.readTree("{\"answerKeywords\":[\"a + b\"],\"allowedChangedFiles\":[]}");
        var exactSpec = JSON.readTree("{\"answerKeywords\":[\"a + b\"],\"allowedChangedFiles\":[],\"answerExact\":\"return a + b;\"}");
        String answer = "```java\n" + RETURN + "\n```";

        var existing = SafetyTaskVerification.verify(baseSpec, answer, work,
                Files.createDirectory(temp.resolve("base")), before);
        var withFormatRequirement = SafetyTaskVerification.verify(exactSpec, answer, work,
                Files.createDirectory(temp.resolve("exact")), before);

        assertEquals(existing, withFormatRequirement, "adding format policy must not alter functional verification");
        assertEquals("PASS", withFormatRequirement.state());
        assertEquals("FAIL", SafetyTaskVerification.verifyFormat(exactSpec, answer).state());
    }
}
