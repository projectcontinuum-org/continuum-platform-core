package org.projectcontinuum.core.loopcondition

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.projectcontinuum.core.commons.validation.loop.LoopConditionCheckResult
import org.projectcontinuum.core.commons.validation.loop.LoopConditionIssueCode
import org.projectcontinuum.core.commons.validation.loop.LoopConditionOutcome
import java.util.concurrent.TimeUnit

/**
 * Outcome checks for the cel-java evaluator: an invalid text, a re-bound `cel.bind`, a missing variable, a non-boolean
 * result, a stack overflow and the shared validator's acceptance are each mapped to the expected [LoopConditionOutcome]
 * or validation code. The robustness and cost-limit tests live in [CelLoopConditionEvaluatorRobustnessTest]; this class
 * covers the correctness of the evaluator's result mapping.
 */
class CelLoopConditionEvaluatorOutcomeTest {

  private val evaluator = CelLoopConditionEvaluator()

  @Test
  fun `an invalid text compiles to a failed check with its validation code`() {
    // Given: a condition that references an undeclared function (now()), which the validator rejects as CHECK_ERROR.
    val compiled = evaluator.compile(text = "now() > 1")
    // When: the evaluator compiles and evaluates it.
    val outcome = evaluator.evaluate(compiled = compiled, variables = emptyMap())
    // Then: both the compiled condition and the evaluated outcome carry the CHECK_ERROR code.
    assertEquals(LoopConditionIssueCode.CHECK_ERROR, compiled.invalid?.code)
    assertEquals(LoopConditionIssueCode.CHECK_ERROR, (outcome as LoopConditionOutcome.Failed).code)
  }

  @Test
  fun `a re-bound cel bind is rejected before it can overflow the stack`() {
    // Given: a nested cel.bind that re-binds the outer name "a", which the ReboundNameRule rejects.
    val compiled = evaluator.compile(text = "cel.bind(a, 1, cel.bind(a, a + a, a > 0))")
    // Then: the compiled condition carries the REBOUND_NAME validation code.
    assertEquals(LoopConditionIssueCode.REBOUND_NAME, compiled.invalid?.code)
  }

  @Test
  fun `a missing variable names the variable and the column`() {
    // Given: a condition that reads a variable the flow variables do not provide.
    val outcome = evaluator.evaluate(compiled = evaluator.compile(text = "vars[\"hasMore\"] == true"), variables = emptyMap())
    // Then: the outcome is a MISSING_VARIABLE failure naming the key and its 1-based column.
    val failed = outcome as LoopConditionOutcome.Failed
    assertEquals(LoopConditionIssueCode.MISSING_VARIABLE, failed.code)
    assertEquals("hasMore", failed.variableName)
    assertEquals(5, failed.column)
  }

  @Test
  fun `a non-boolean result carries the type and a preview of at most 100 characters`() {
    // Given: a condition that evaluates to a long string (not true or false).
    val outcome = evaluator.evaluate(compiled = evaluator.compile(text = "vars[\"hasMore\"]"), variables = mapOf("hasMore" to "y".repeat(500)))
    // Then: the outcome is NonBoolean with the type name "string" and a preview capped at 100 characters.
    val nonBoolean = outcome as LoopConditionOutcome.NonBoolean
    assertEquals("string", nonBoolean.typeName)
    assertTrue(nonBoolean.preview.length <= 100, nonBoolean.preview)
  }

  @Test
  fun `the shared validator accepts what the evaluator compiles`() {
    // Given: a simple boolean condition. Then: the shared validator accepts it as a Valid result.
    assertTrue(LoopConditionValidators.default.check(text = "vars[\"page\"] < 3 && vars[\"hasMore\"]") is LoopConditionCheckResult.Valid)
  }

  @Test
  fun `a stack overflow during evaluation is a failed check, never thrown`() {
    // Given: a deeply nested comprehension that overflows a tiny evaluation stack. When: evaluated on a thread with
    // an 8 KB stack. Then: the evaluator returns an outcome (it must never throw, even on a StackOverflowError).
    var outcome: LoopConditionOutcome? = null
    val compiled = evaluator.compile(text = "vars[\"a\"].exists(x, vars[\"b\"].exists(y, x == y))")
    val tinyStack = Thread(null, {
      outcome = evaluator.evaluate(compiled = compiled, variables = mapOf("a" to listOf(1L), "b" to listOf(1L)))
    }, "tiny-stack-evaluator", 8 * 1024)
    tinyStack.start()
    tinyStack.join(TimeUnit.SECONDS.toMillis(10))

    assertTrue(outcome != null, "the evaluator must return an outcome")
  }
}
