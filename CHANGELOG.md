
# Changelog

All notable changes to Suspendo are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## Unreleased

### Added

- **Console side-effect resolution page — the D12 evidence queue's face** (design notes D25 slice 6; issue [#302](https://github.com/suspendo-dev/suspendo/issues/302)) — the `suspendo-console` registry's Side effects page over `SideEffectResolutionOps`: the unknown-outcome list renders `listUnknownSideEffects()` in the journal's oldest-first order with the idempotency key and the age in the admin listing's ISO-8601 shape (a record without a creation time renders "unknown"), and keys past the host-declared `sideEffectMaxKeyAge` guardrail — a new `ConsoleConfig` knob, typed like the engine's per-call `maxKeyAge` and validated positive and finite at install — are called out inline with the same rule the engine applies (`isKeyExpired`: a key with no creation time is expired too); the per-call `maxKeyAge` is declared at workflow call sites and never persisted, so the console cannot read it back and the host declares the guardrail its call sites use, the same host-declared-domain pattern as `ConsoleConfig.queueSpecs`. Per-row resolution forms drive the three guarded ops — resolve-complete (payload field), resolve-fail (message field; blank means `null`, the admin routes' optional-body posture) and allow-retry — and answer 303 back to the list with every typed outcome rendered as the flash, the admin routes' mapping 1:1: `RESOLVED` naming what landed, `NOT_FOUND`, `ALREADY_RESOLVED`, and `LIVE_LEASE` ("currently holds a live lease") honestly refused while a worker may be running. Registered under the `SideEffectResolutionOps` capability gate: hidden from the navigation without the capability, the 501-equivalent notice when addressed directly, the same gate covering its form-post route. No JavaScript, no admin-route contract change, no journal change.
