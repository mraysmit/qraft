# Task List: Interface Contract and Browser Test

**Date:** 2026-12-13
**Status:** Complete and archived on 2026-12-13, uncommitted. At the owner's word of 2026-12-12, "do both A and B",
the two findings the coverage review left to the owner
([`task-list-ui-test-coverage-2026-12-12.md`](task-list-ui-test-coverage-2026-12-12.md), decision 7).
**Last updated:** 2026-12-13 (written; steps 1 to 7 done; the default suite passed locally; archived)
**Standards:** [`PROJECT_STANDARDS.md`](../PROJECT_STANDARDS.md)

## 1. Goal

- **B, the contract.** What the interface reads from the API has one definition, the zod schemas of
  `src/main/ui/src/api/schemas.ts`, checked against answers a real server gives, so a field the interface starts to
  require, or a value it stops accepting, fails the build.
- **A, the browser.** The built interface runs in a real browser against server containers in the Docker suite, so
  what jsdom neither renders nor enforces, such as layout, the content security policy and the live watch's stream,
  is tested.

## 2. Why

- `AdminUiDataContractTest` read each answer from a real server and checked it against field lists typed out in Java,
  a copy of the schemas nothing tied to them. A field made required in `schemas.ts`, with the Vitest fixtures updated
  to match, passed every test, and the page failed in use with "not in the expected form".
- The 431 Vitest tests run in jsdom against a fake API. Nothing executed the built bundle: on 2026-11-14 Chrome
  blocked a style a table adds, found by hand (`src/main/ui/src/csp.ts`).

## 3. The references

- **Consul's UI**, from memory and not read again for this list: its tests run in headless Chrome, against API
  answers mocked by hand rather than a real server. Qraft's browser test runs against server containers, and its
  contract test parses a real server's answers.
- **Testcontainers 2.0.3** has `org.testcontainers.selenium.BrowserWebDriverContainer` in `testcontainers-selenium`,
  which leaves the Selenium version to the project (`provided`).
- **Selenium 4.55.0** is the current release; `selenium/standalone-chromium:4.55.0` runs Grid 4.55.0, built for
  amd64 and arm64, published on 2026-12-12.

## 4. Decisions

Taken under the working rule "where options remain, take the recommended one, say so, and record it as reversible".

1. **The Java test saves the answers; Vitest parses them with the schemas** (option B of the owner's choice).
   `AdminUiDataContractTest` writes each answer it reads to `target/ui-contract/<answer>--<case>.json`;
   `src/api/contract.test.ts` parses each with the schema `client.ts` reads that answer with, by a table of answer
   names. It fails on an answer of a kind the table names but no file holds, on a file the table does not name, and
   on any answer a schema refuses. The Java test keeps what the schemas cannot check: status, headers, the values the
   scenario produces, and fields absent rather than null; its field lists are gone. Reversible.
2. **Maven tells Vitest it runs in the build by a command-line argument, `--mode=maven`,** not an environment variable,
   which tests may not depend on (PROJECT_STANDARDS 5). In that mode the saved answers are required; a run outside
   Maven, with none saved, skips the contract test. Surefire's tests run first in `test`, so the answers are there.
   `BuildPipelineContractTest` checks the argument.
3. **The saved answers are loaded with Vite's `import.meta.glob`,** which `vite/client` types; the project has no
   Node type definitions, and the interface's tests use no Node API.
4. **The browser test is a Java test in the Docker suite** (option A): `DockerAdminUiBrowserTest` starts the isolated
   ACL cluster, puts a `selenium/standalone-chromium:4.55.0` container on its network, and signs in, sees a service
   the API registers arrive in the list, follows its event on the live watch, and opens its page by its address. It
   fails on any warning or error in the browser's console. A failing run saves a screenshot below
   `target/browser-screenshots/`. The browser container's output is captured and audited with the cluster's.
   Reversible.
5. **Selenium is a test dependency, version 4.55.0, its remote and Chrome drivers only,** with
   `testcontainers-selenium` at the Testcontainers version. The runtime dependency list is unchanged, 76 before and
   after; what Selenium brings resolves to versions the project already uses or stays in test scope.
6. **The image is pinned by version tag,** as the project's other images are, and declared a compatible substitute
   for `selenium/standalone-chrome`, the name Testcontainers knows.

## 5. Rules

- Strict test-first: each change starts from a test seen to fail for the right reason; a test of what exists is also
  seen to fail against a deliberate break, made in `C:\qx11` alone and undone.
- No Mockito; no whole-page role queries in Vitest (PROJECT_STANDARDS 8.2).
- Small checks run locally; the suites run on Jenkins once the owner has pushed.

## 6. Steps

1. **The contract test** (`src/api/contract.test.ts`).
2. **Maven's mode** (`pom.xml`, `BuildPipelineContractTest`).
3. **The Java test saves the answers and drops its copy of the fields** (`AdminUiDataContractTest`).
4. **The browser test** (`DockerAdminUiBrowserTest`, `pom.xml`).
5. **What the browser found:** the header and the status strip.
6. **The browser test against the content security policy.**
7. **Documents:** TESTING.md, PROJECT_STANDARDS 8.2, the handover.

## 7. Record

Vitest runs are from the scratch copy of `src/main/ui`; Maven and Docker runs from `C:\qx11`, a clone of the workspace
with the changed files copied over it.

- **Step 1, the contract test** (2026-12-12). Red, in Maven's mode with no saved answer: "AdminUiDataContractTest
  saved no such answer below target/ui-contract/", all 33 kinds missing. Outside Maven's mode it skips.
- **Step 2, Maven's mode** (2026-12-12). Red:
  `BuildPipelineContractTest.theBuildRunsVitestInMavensModeAfterTheJavaTestsHaveSavedTheirAnswers`, on the `vitest`
  execution's arguments. Green with `<arguments>test -- --mode=maven</arguments>`.
- **Step 3, the saved answers** (2026-12-12). `AdminUiDataContractTest`, 9 tests, saves 50 answers of the 33 kinds.
  Maven then ran `vitest run --coverage --mode=maven`: 39 files, 434 tests, the contract test parsing all 50. Two
  breaks of `schemas.ts`, in `C:\qx11` alone, each failed it, naming the files: a field the server does not send
  (`raft-status--leader.json` and `storage--leader.json`), and `complete` taken out of an event page's `status` (all
  five `events--` files). The Java copy of the fields would have passed both.
- **Step 4, the browser test** (2026-12-12). `testcontainers-selenium` 2.0.3 and Selenium 4.55.0 in `pom.xml`; the
  runtime dependency list unchanged. The first runs found two things of the test's own: the image needed declaring a
  substitute for `standalone-chrome`, and the first pull of the image passed the default 90 s, so the class has the
  10 minutes of the other Docker classes. Then it failed on the interface itself (step 5).
- **Step 5, what the browser found** (2026-12-12). In Chromium's window, about 940 px wide, the click on "Events" was
  intercepted: the screenshot showed the title broken into a column of letters and the navigation wrapped below
  Ant Design's 64 px header, under the management banner and the status strip, its white links unreadable there. The
  header now grows with what it holds, its parts wrapping onto rows (`App.tsx`), and the browser test passed. The same
  screenshot showed "Security profile: developmentAccess control: on": a fragment is one item of a `Space`, so no
  separator came between them. Red first in Vitest (`views/operate.test.tsx`, "separates every item from the next");
  green once the two are an array of items (`StatusStrip.tsx`).
- **Step 6, the content security policy** (2026-12-13). With `nonceRuntimeStyles` made to do nothing, in `C:\qx11`
  alone, the browser test failed on two console errors, "Applying inline style violates the following Content Security
  Policy directive 'style-src 'self' 'nonce-…''", the defect of 2026-11-14 that jsdom cannot see. Restored.
- **Step 7, documents** (2026-12-13): TESTING.md, the contract flow, the browser test, its image and its screenshots;
  PROJECT_STANDARDS 8.2, the schemas as the one definition and the browser test.
- **The default suite, locally** (2026-12-13), `clean install` from `C:\qx11` after the earlier logs were moved out of
  the tree: 2,155 tests, and Vitest 435 through `vitest run --coverage --mode=maven`, the contract test parsing the
  answers the Java test saved in the same run; every coverage gate met; no failures, errors or skips, in 5 min 53 s.
  The audit read 620 files: no unflagged error line, no unflagged stack trace, no crash file, no Maven error line. The
  browser test passed alone in the Docker suite's way, against the jar of the same sources, in 37 s once the image was
  pulled; its class's Docker archive, the browser container's output included, passed its audit.
- **Still to do:** the three suites on Jenkins once the owner has pushed, with their logs audited; the first run pulls
  the browser image on the Jenkins agent.
