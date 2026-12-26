# Verification and open work

This is version 0.1. It is not a 1.0, and no production use is claimed.

## Checked on 22 and 23 December 2026

Phone: realme RMX3031, Android 13. Test site: ERPNext v16.64.0 in Docker on a desktop, made by [scripts/test-site](../scripts/test-site/compose.yml), with 1,200 items. It has no HR or CRM app.

| What | How | Result |
| --- | --- | --- |
| Rust engine | `cargo test --workspace --locked` on the desktop | 38 passed, 1 optional test skipped |
| Bridge and sample | `BridgeTest` on the phone: Keystore, the write barrier, loopback sign-in, offline reading, every sample list and document | 8 passed |
| Selling | Real saves through the app's screens: order with auto-fill, submit, delivery note, invoice, payment. Stock, totals, outstanding amount and status compared on the server | Passed |
| Buying | Purchase order, receipt, inspection, invoice, payment draft, stock compared | Passed |
| Making | Work order from a bill of materials, materials moved, job started, paused, resumed, finished, product into stock | Passed |
| Document actions | Submit, cancel, amend, duplicate, delete, comment, assign, share, follow, tags, rename, email into the queue, hold, close, reopen, and approval by a workflow | Passed |
| Several at once | 12 tasks and 3 orders changed, tagged, assigned, submitted, cancelled, deleted, printed and exported together, 2 requests approved together. What the server refused was named and stayed selected | Passed |
| Items of submitted orders | Quantity, price, date, added and removed rows in a sales and a purchase order. A stale copy, a quantity below what was delivered and removing a delivered row were refused | Passed |
| Files | A 300 KB upload read back byte for byte, a PDF, Excel and CSV exports | Passed |
| Everything there is | Every DocType of the site: definition, list and newest document. Every report. Every narrowed search. Every module and dashboard | All open. 8 reports need a choice first or belong to one country and were left out |
| Few permissions | A user with two shop floor roles: 128 lists, all screens, a stock transfer | Passed |
| No connection | Two edits and a new draft saved offline, sent by themselves afterwards. One had changed on the server: kept as a conflict, nothing overwritten, then resolved | Passed |
| Session ends | All sessions ended on the server: the app asks to sign in and returns to the same screen | Passed |
| Rough handling | 300 screens opened faster than they load, 2,700 random touches, the app stopped with text typed | No crash, text kept |
| Speed | Minified release build: start when signed in 0.41 to 0.48 s, 14 fast swipes through items with 2% late frames, 75 MB of memory. Local network | Good |
| Reading a real site | Read-only use against a live Frappe and ERPNext v16 site. The server's change log showed no writes | Displayed correctly |

`bash scripts/test-site/test.sh` repeats the saving tests, `test.sh offline` the connection and session tests.

## Not proven yet

- **HR and CRM on a server**: attendance, leave, expense claims, CRM leads and deals. They have only met the sample workshop.
- **Frappe and ERPNext v15** beyond the saving tests. Frappe 15.131.0 and ERPNext 15.129.2 were tried on 26 December 2026 with a throwaway site on an emulator. Selling, buying, making, submitted order changes, cancel and amend, approvals, bulk actions, prints, report export, offline sync, an ended session and a shop floor user passed. In the sweeps, customer and supplier search fails once and falls back to a plain search, Payment Gateway Account does not open without the payments app, and two tax reports need setup. Making a production plan from a sales order has no v15 method. Not tried: a real phone, HR and CRM.
- **Sign-in variety.** Password with a code, company single sign-on.
- **Self-update.** The signed 0.1.0 reads the published update feed and accepts its signature. Going from one version to the next needs a second release.
- **Slow mobile networks**, and documents with hundreds of rows.
- **Other phones.** Everything ran on one. TalkBack, tablets and landscape are untested.

## Known limits

Left to the desk: subcontracted orders' items once submitted, applying assignment rules by hand, importing data, calendar, Kanban, Gantt and tree views, and building reports or print formats.

The app does not run client scripts, custom buttons or web components from a site. Rich text is edited as plain paragraphs. Reports and dashboards that depend on their own JavaScript may show fewer filters, or need the desk. Insights opens in the browser.

## Phone checklist

Use the sample workshop, or a throwaway site with a signed build that allows changes.

| Area | Try this |
| --- | --- |
| Sign-in | Enter an address, sign in with a password and with a code, sign out, sign in through the browser from a setup QR code |
| Home | Compare modules with the desk, open a shortcut, a recent document and something assigned to you |
| Lists | Select several and act on them, status, filter, order, search, scroll past 40 rows, pull to refresh, then the same with no connection |
| Documents | All tabs, a table row, linked documents, a comment, print to PDF, share, open in browser |
| Forms | New order from nothing: save with gaps, choose a customer and items, change an item, scan one, save, edit, submit, create from it, cancel, amend |
| Shop floor | Start, pause and resume a job, record output, move materials, record production, stock check, scan a batch |
| Offline | Save a new draft with no connection, reconnect, send it, and change the same document in the desk first |
| Reports | Filters, sorting, sideways scrolling, export |
| Alerts | Receive one with the app closed, open it, mark all as read |
| Looks | Light, dark, largest text, TalkBack on the sign-in, list, document and form screens |
| Updates | Upgrade from one signed version to the next, and refuse a tampered file |

## Optional test against a site

Only on a **disposable** HTTPS Frappe v16 site with ERPNext. Set `ERP_TEST_SITE`, `ERP_TEST_USER` and `ERP_TEST_PASSWORD` in a local secret store, and `ERP_TEST_CONFIRM` to `disposable:https://your-test-origin`. Run `cargo test --locked -p erp-core --test test_site -- --ignored`. It signs in and reads the desk start-up, Item metadata and a list. Never put credentials in source or test output.
