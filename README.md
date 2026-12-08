# Task 2: Connect Mock APIs and Webhooks (Simulated Lead Routing)

Fictional practice case. No real clients, accounts, credentials or personal data.
Everything runs on this computer only (127.0.0.1). No real API or production system is called.

![Workflow map](workflow-map.png)

## 1. What this task does
The Task 1 routing rules are now connected to two local mock endpoints:
1. A mock API (GET /api/events) supplies the sample event records.
2. Each event is validated and routed with the Task 1 rules.
3. The result is sent to a mock webhook (POST /webhook/lead-routed), which accepts it (HTTP 200)
   or rejects it (HTTP 400).

## 2. Files
| File | Purpose |
|---|---|
| workflow-map.png / .dot | Original-to-output workflow (deliverable) and its source |
| MockIntegration.java | Mock server, client, routing rules and self-checks in one file |
| input/mock-input.json | Supplied sample events (24). Same data as practice-data.csv, unchanged |
| input/practice-data.csv | Original practice input, unchanged |
| input/data-dictionary.csv | Original field descriptions, unchanged |
| input/validation-template.csv | Original blank template, unchanged |
| input/task1-routed-output.csv | Task 1 result, used as the baseline to compare against |
| input/empty-input.json | SYNTHETIC input: an empty list, used for T02 |
| input/synthetic-test-events.json | SYNTHETIC input: 4 test events (1 valid, 3 invalid), used for T03 |
| output/normal-routed-output.csv | Routed result for the 24 events (+ webhook_status column) |
| output/empty-routed-output.csv | Result for the empty input (header only) |
| output/synthetic-routed-output.csv | Result for the synthetic events |
| output/integration-log.csv | Every API and webhook call: method, endpoint, HTTP status, event_id |
| output/validation-results.csv | Filled validation template (T01 to T05) |
| evidence/run-log.txt | Console output of the run |
| evidence/run-screenshot-*.png | Screenshots of the run on my laptop |

## 3. Mock endpoints
| Method | Endpoint | What it does | Answers |
|---|---|---|---|
| GET | /api/health | Shows the mock server is up | 200 |
| GET | /api/events | Returns the JSON file as a list of events | 200, 500 if file missing |
| POST | /webhook/lead-routed | Receives one routing result | 200 accepted, 400 invalid payload, 405 wrong method |
| any | other path | Not defined | 404 |

Sample webhook payload sent for one event:

    {"event_id":"EVENT-0011","lead_id":"LEAD-0011","state":"ESCALATED",
     "owner":"SMB Team Lead","reason":"not closed and attempt is 3"}

## 4. Assumptions and decisions
- Field names and meaning are the same as Task 1 (event_id, lead_id, segment, status, attempt).
  Allowed values: segment = Enterprise, Mid-market, Small business; status = open, pending, closed;
  attempt = 1, 2, 3.
- The routing rules are reused from Task 1 without change (first match wins, closed beats attempt 3).
  Proof: the Task 2 result matches the Task 1 result for 24 of 24 rows.
- A real local HTTP server is used (Java's built-in com.sun.net.httpserver), so the calls are real
  HTTP requests, but only to 127.0.0.1 and on a free port chosen at run time.
- The webhook must receive 5 fields (event_id, lead_id, state, owner, reason) and the state must be
  one of the 5 routing states. Otherwise it answers 400.
- Events that fail validation are still sent to the webhook as NEEDS_REVIEW with owner
  Operations Reviewer, so the reviewer is notified. Missing values are never filled in.
- The mock API only serves the file chosen by the program. The caller cannot choose a file path.
- No retries: if the webhook does not answer 200, the code is shown in the webhook_status column.

## 5. Original-to-output workflow
input/mock-input.json -> mock API GET /api/events -> read each event -> validate and route (Task 1 rules)
-> POST to mock webhook -> 200 or 400 -> output/normal-routed-output.csv and output/integration-log.csv

Changes from the original input: the original values are not changed. The output adds route_state,
owner, reason and webhook_status columns.

## 6. Tools, steps and run
Tools:
- Java (run tested with JDK 21; needs JDK 11 or later). No extra libraries.
- Graphviz, to draw the workflow map from workflow-map.dot
- JSON and CSV files for input, output and test records
- AI assistant (Claude)

Steps:
1. Reviewed mock-input.json, practice-data.csv and data-dictionary.csv. Checked that the JSON and
   the CSV contain the same 24 records.
2. Reused the Task 1 rules as the baseline.
3. Wrote the mock server with three endpoints.
4. Wrote the client: call API, route, build payload, call webhook, write outputs.
5. Created two synthetic inputs (empty list, 4 test events) for the missing-input and
   constraint-violation tests.
6. Ran the program. It compares expected and observed results and writes output/validation-results.csv.
7. Broke one routing rule on purpose in a scratch copy and confirmed that test T01 then FAILS,
   so the checks are able to detect errors.

Setup and run (open this folder as the working directory):

    javac MockIntegration.java
    java MockIntegration

In VS Code: File > Open Folder > select this folder, open MockIntegration.java, click Run.
Each run rewrites the files in output/. The port number in the first line changes on every run.

## 7. Results
| State | Records (normal run) |
|---|---|
| ASSIGNED | 5 |
| FOLLOW_UP | 5 |
| ESCALATED | 5 |
| CLOSED | 9 |
| NEEDS_REVIEW | 0 |
| Total | 24 |

Webhook: 24 of 24 calls answered HTTP 200, and the server counted 24 accepted payloads.

## 8. Validation
| Test | Case | Expected | Observed | Result |
|---|---|---|---|---|
| T01 | Normal input (24 events) | 24 routed, 24 webhook 200, same as Task 1 | same | PASS |
| T02 | Empty input (empty list) | API 200, 0 events, 0 webhook calls, no crash | same | PASS |
| T03 | Constraint violation (4 synthetic events) | 1 ASSIGNED, 3 NEEDS_REVIEW, 4 webhook 200 | same | PASS |
| T04 | Webhook payload without lead_id | HTTP 400, message "lead_id is missing" | same | PASS |
| T05 | Unknown endpoint /api/unknown | HTTP 404 | HTTP 404 | PASS |

5 of 5 cases passed. Full text and evidence file names are in output/validation-results.csv.

## 9. Limitations
- The JSON reader only supports flat objects. Values that contain quotes, commas or braces are not supported.
- The mock server and the client run in the same program, so this simulates an integration; it is not
  two separate systems.
- No login or API keys are used because the endpoints are local mocks. A real API would need
  credentials, which must be kept out of the files.
- No retries and no duplicate event_id check. Each call has a 5 second time limit.
- Values are case-sensitive ("Open" goes to NEEDS_REVIEW).
- The webhook only counts accepted payloads; it does not store them. The record of what was sent is
  output/integration-log.csv.

## 10. Assistance
Prepared with help from an AI assistant (Claude).
