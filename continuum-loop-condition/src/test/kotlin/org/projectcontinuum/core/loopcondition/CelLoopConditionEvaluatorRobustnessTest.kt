package org.projectcontinuum.core.loopcondition

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.projectcontinuum.core.commons.validation.loop.LoopConditionIssueCode
import org.projectcontinuum.core.commons.validation.loop.LoopConditionLimits
import org.projectcontinuum.core.commons.validation.loop.LoopConditionOutcome
import java.util.concurrent.TimeUnit

/**
 * Conditions that are valid CEL but would stall or exhaust the orchestrator without the cost limits: each ends within
 * 100 ms with LIMIT_EXCEEDED naming the limit, and the evaluator never throws (no OutOfMemoryError, no
 * StackOverflowError). A condition whose every value is within the caps but that repeats expensive calls stops at the
 * evaluation time budget instead. One long function call cannot be stopped from inside: the evaluator reports the
 * budget only after the call returns, which is why the orchestrator runs it on a separate thread with a bounded wait.
 *
 * The correctness of the evaluator's result mapping (invalid text, missing variable, non-boolean, re-bound names, stack
 * overflow, shared-validator acceptance) is covered by [CelLoopConditionEvaluatorOutcomeTest].
 */
class CelLoopConditionEvaluatorRobustnessTest {

  private val evaluator = CelLoopConditionEvaluator()

  private val nestedBindDoublings: String = buildString {
    append("cel.bind(x0, \"ab\", ")
    (1..29).forEach { level -> append("cel.bind(x$level, x${level - 1} + x${level - 1}, ") }
    append("size(x29) > 0")
    repeat(times = 30) { append(")") }
  }

  private val hostileConditions: Map<String, String> = mapOf(
    "a million-element list" to "lists.range(1000000).size() > 0",
    "a ten-step replace chain" to "\"a\"" + ".replace(\"a\", \"aaaaaaaa\")".repeat(10) + ".size() > 0",
    "sets contains over two 60,000-element lists" to "sets.contains(lists.range(60000), lists.range(60000))",
    "29 nested cel bind doublings" to nestedBindDoublings,
    "a 100 x 100 x 100 nested map" to "lists.range(100).map(a, lists.range(100).map(b, lists.range(100).map(c, c))).size() > 0",
    "a string built from a variable" to "vars[\"s\"].replace(\"a\", vars[\"s\"]).size() > 0",
  )

  @Test
  fun `every hostile condition ends within 100 ms with a cost limit and never throws`() {
    // Given: six valid-CEL conditions that would exhaust the orchestrator (huge lists, replace chains, set operations,
    // nested binds, nested maps, unbounded string growth). When: each is evaluated. Then: each ends within 100 ms with
    // a LIMIT_EXCEEDED failure that names the limit, and the evaluator never throws.
    evaluator.warmUp()
    val variables = mapOf("s" to "a".repeat(5000))

    hostileConditions.forEach { (label, condition) ->
      assertTrue(evaluator.compile(text = condition).invalid == null, "$label must be a valid condition")
      val startNanos = System.nanoTime()
      val outcome = evaluator.evaluate(compiled = evaluator.compile(text = condition), variables = variables)
      val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

      assertTrue(outcome is LoopConditionOutcome.Failed, "$label: $outcome")
      val failed = outcome as LoopConditionOutcome.Failed
      assertEquals(LoopConditionIssueCode.LIMIT_EXCEEDED, failed.code, "$label: ${failed.message}")
      assertTrue(failed.message.contains("at most") || failed.message.contains("1000"), "$label names the limit: ${failed.message}")
      assertTrue(elapsedMillis < 100, "$label took $elapsedMillis ms")
    }
  }

  @Test
  fun `a macro repeating an expensive function stops at the time budget, far below Temporal's deadlock threshold`() {
    // Given: a comprehension that repeats an expensive set-membership check over two 10,000-element lists. When:
    // evaluated. Then: the evaluation stops at the time budget (well under Temporal's one-second deadlock detector)
    // with a LIMIT_EXCEEDED failure naming the time budget.
    evaluator.warmUp()
    val condition = "lists.range(20).all(i, sets.contains(lists.range(10000), lists.range(10000).reverse())) && vars[\"x\"] == 1"
    val compiled = evaluator.compile(text = condition)
    assertTrue(compiled.invalid == null, "the condition is valid: ${compiled.invalid}")

    val startNanos = System.nanoTime()
    val outcome = evaluator.evaluate(compiled = compiled, variables = mapOf("x" to 1L))
    val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

    val failed = outcome as LoopConditionOutcome.Failed
    assertEquals(LoopConditionIssueCode.LIMIT_EXCEEDED, failed.code, failed.message)
    assertTrue(
      failed.message.contains("the condition took longer than ${LoopConditionLimits.MAX_EVALUATION_MILLIS} ms to evaluate"),
      failed.message,
    )
    assertTrue(elapsedMillis < 800, "the check must end well before Temporal's one-second deadlock detector, took $elapsedMillis ms")
  }

  @Test
  fun `the time budget lets a condition finish within it and stops one that runs past it`() {
    // Given: a fake-clock evaluator whose budget is 200 ms. When: a fast condition is evaluated, it returns True.
    // Then: a slow condition whose callback advances the fake clock past the budget stops at the second value.
    var nowNanos = 0L
    val budgetMillis = 200L
    val fakeClockEvaluator = CelLoopConditionEvaluator(
      validator = LoopConditionValidators.cel,
      environment = LoopCelEnvironment.shared,
      timeBudget = { LoopConditionTimeBudget(budgetMillis = budgetMillis, nanoClock = { nowNanos }) },
    )
    val compiled = fakeClockEvaluator.compile(text = "vars[\"page\"] < 3")

    assertEquals(LoopConditionOutcome.True, fakeClockEvaluator.evaluate(compiled = compiled, variables = mapOf("page" to 1L)))

    val slowCompiled = fakeClockEvaluator.compile(text = "vars[\"items\"].all(item, item > 0)")
    val slowVariables = mapOf("items" to listOf(1L, 2L, 3L))
    var callbacks = 0
    val slowEvaluator = CelLoopConditionEvaluator(
      validator = LoopConditionValidators.cel,
      environment = LoopCelEnvironment.shared,
      timeBudget = {
        val budget = LoopConditionTimeBudget(budgetMillis = budgetMillis, nanoClock = { nowNanos })
        dev.cel.runtime.CelEvaluationListener { expression, value ->
          callbacks += 1
          nowNanos += TimeUnit.MILLISECONDS.toNanos(budgetMillis)
          budget.callback(expression, value)
        }
      },
    )
    val failed = slowEvaluator.evaluate(compiled = slowCompiled, variables = slowVariables) as LoopConditionOutcome.Failed

    assertEquals(LoopConditionIssueCode.LIMIT_EXCEEDED, failed.code, failed.message)
    assertTrue(failed.message.contains("took longer than 200 ms to evaluate"), failed.message)
    assertEquals(2, callbacks, "the evaluation stops at the first value produced after the budget ran out")
  }

  @Test
  fun `one long function call ends with the time budget only after it returns, so the orchestrator must bound the wait`() {
    // Given: a single sets.equivalent call over two 9,000-element lists (about one second). When: evaluated. Then:
    // the evaluator reports the time budget only after the call returns, which is why the orchestrator bounds the
    // wait on a separate thread rather than relying on the evaluator alone.
    evaluator.warmUp()
    val compiled = evaluator.compile(text = "sets.equivalent(vars[\"a\"], vars[\"b\"])")
    val oneElementLists = (0 until 9000).map { index -> listOf(index.toLong()) }

    val outcome = evaluator.evaluate(compiled = compiled, variables = mapOf("a" to oneElementLists, "b" to oneElementLists.reversed()))

    val failed = outcome as LoopConditionOutcome.Failed
    assertEquals(LoopConditionIssueCode.LIMIT_EXCEEDED, failed.code, failed.message)
    assertTrue(failed.message.contains("the condition took longer than 200 ms to evaluate"), failed.message)
  }

  @Test
  fun `an evaluation on an interrupted thread stops at the next value and keeps the interrupt flag`() {
    // Given: a condition evaluated on a thread whose interrupt flag is set. When: the evaluator runs. Then: it
    // stops at the first value produced after the interrupt and leaves the interrupt flag set for the thread's owner.
    val compiled = evaluator.compile(text = "lists.range(500).map(i, i + vars[\"x\"]).size() > 0")
    var callbacksAfterInterrupt = 0
    val countingEvaluator = CelLoopConditionEvaluator(
      validator = LoopConditionValidators.cel,
      environment = LoopCelEnvironment.shared,
      timeBudget = { dev.cel.runtime.CelEvaluationListener { _, _ -> callbacksAfterInterrupt += 1 } },
    )

    Thread.currentThread().interrupt()
    val outcome = try {
      countingEvaluator.evaluate(compiled = compiled, variables = mapOf("x" to 1L))
    } finally {
      assertTrue(Thread.interrupted(), "the interrupt flag stays set for the thread's owner")
    }

    val failed = outcome as LoopConditionOutcome.Failed
    assertEquals(LoopConditionIssueCode.LIMIT_EXCEEDED, failed.code, failed.message)
    assertTrue(failed.message.contains("interrupted"), failed.message)
    assertEquals(1, callbacksAfterInterrupt, "the evaluation stops at the first value")
  }
}
