# Booking contracts implementation plan

Goal: Match the read-only Hotel and Transfer services and prevent transfers to stale hotel addresses.

Architecture: Keep supplier-specific wire DTOs. Persist transfer details on booking steps; resolve hotel address and vehicle route type from supplier catalogs. Use existing order lock and compensation flow for dependent transfers.

Constraints: Never modify t-amada-services. Never commit or push. Preserve existing working tree changes.

- [x] Hotel: test supplier rooms array for December 12–15 with two room IDs, meal selections and different quantities; require roomId or UUID variantId, reject category-only and conflicting IDs; serialize only supplier fields.
- [x] Transfer data: add request/response/persistence fields destinationAddress, outboundTime, returnTime, transferRouteType; preserve Java compatibility constructors; test timezone validation and serialization.
- [x] Transfer lifecycle: resolve catalog hotel address and vehicle route type, validate round trip timestamps; update address on hotel replacement and compensate existing transfers before replacing/cancelling hotel; prevent supplier dispatch without active hotel.
- [x] Verification: run focused tests then regression suite; review relevant diff; report any unavailable live service checks.

Review focus: compensation failure must block replacement; no timezone-free times; no reliance on a return flight; no fallback to locationTag; old pending orders must fail safely.

Verified: full Maven suite passed (515 tests, 13 Docker-dependent skips), then added JPA-to-HTTP hotel acceptance test passed (4/4 Spring context tests) and strengthened route replacement tests passed (43/43 service tests). Real suppliers were not booked. V21 migration was not applied to a live PostgreSQL database because Docker is unavailable. Two review findings (replacement times and sold-out hotel address retention) fixed and covered. All changes remain uncommitted.
