# Configuration validation and timing

Follow-up to the [configuration review](configuration-review-2026-12-30.md). D1 and D2 have tests
written locally. Record each failure on Jenkins before changing the corresponding implementation.

## D1. Refuse unusable settings before startup

[Consul's configuration builder](https://github.com/hashicorp/consul/blob/main/agent/config/builder.go)
checks listener addresses for conflicts. [HashiCorp Raft](https://github.com/hashicorp/raft/blob/main/configuration.go)
checks for duplicate member identities and addresses. Qraft must check the names after trimming, before
inserting them into a map. It must also preserve the separator used in the bootstrap description.

- [ ] Reject duplicate trimmed names and names containing `=`. Keep the sorted bootstrap list and
  correct the reference's description of contact order.
- [ ] Check Raft host and port syntax at configuration time and use the same parsing rules when
  dialling. Check real gRPC delivery to a bracketed address, preserve different advertised and
  listener ports, and keep the sole member's ephemeral port option.
- [ ] Reject overlapping client HTTP and DNS TCP listeners before opening resources. Allow different
  addresses, different ports and two independent ephemeral ports.

## D2. Honour the documented timing bounds

- [ ] Treat `catalog.registrationRetryMinMs` as a floor after jitter, including after a successful
  registration resets the delay. Keep the cap, exponential growth and cancellation checks.
- [ ] Use `servers.requestTimeoutMs` as the overall client DNS read budget and divide the remaining
  time among untried servers. The default stays five seconds. A single DNS query must get an answer
  from a healthy second server while the first read is held. Keep ordinary forwarded reads and server
  DNS separate.
- [ ] Give client departure and termination one shutdown deadline. Check the remaining allowance
  offered to the executor after deregistration consumes 20 seconds on an injected clock. Keep waiting
  for safe resource release separate from reporting a missed deadline.
- [ ] Update the configuration reference and audit the retained build logs and reports. Recheck the
  Java branch count after the default suite passes.
