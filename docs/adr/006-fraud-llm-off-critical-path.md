# ADR-006: LLM Explains Fraud Decisions — Never Decides

**Status**: Accepted
**Date**: 2026-11-28
**Deciders**: Parag Nirwan
**Technical Story**: #15, #16

---

## Context
Fraud check must be fast (<100ms) and deterministic. LLM calls are slow (seconds), non-deterministic, costly, and hard to audit. But LLM explanations are valuable for human reviewers.

## Decision
**Two-stage fraud pipeline:**

1. **Rules engine (sync, <10ms)** — Deterministic rules:
   - Order value vs user history
   - Account age (new = risk)
   - Velocity (many orders in short window)
   - Address mismatch (billing ≠ shipping)
   - Email domain reputation
   - Output: `APPROVE` | `REJECT` | `REVIEW`

2. **LLM explanation (async, 5s timeout)** — Only for `REVIEW`:
   - Spring AI → structured JSON: `{riskLevel, reasons[], suggestedAction, confidence}`
   - Timeout/fallback: if LLM slow/down → order still goes to review queue with rule reasons only
   - Provider configurable: Ollama (local) or cloud

## Consequences
### Positive
- Critical path stays fast, deterministic, auditable
- LLM adds value (explanation) without risk
- Fallback = system degrades gracefully
- Eval set (50 orders) measures LLM agreement with rules → CV number

### Negative
- Two code paths to maintain
- LLM prompt engineering needed

### Neutral
- Human review queue always has rule-based reasons; LLM adds color

## Alternatives Considered
| Alternative | Why Rejected |
|-------------|--------------|
| LLM decides (sync) | Latency (seconds) blocks order flow. Non-deterministic = can't test reliably. Cost scales with orders. Hard to audit "why did it reject?" |
| LLM decides (async) | Still non-deterministic. If LLM hallucinates rejection, order lost. |
| Rules only | Misses the "AI integration done right" CV story. No eval set to measure. |

## Links
- Implementation: `services/fraud-service/src/.../FraudRuleEngine.java`, `FraudLlmExplainer.java`
- Eval: `fraud-eval/`, `docs/fraud-eval-report.md`
- Related: ADR-001 (Saga — fraud is a saga step)