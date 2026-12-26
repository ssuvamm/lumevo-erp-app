# Changes

## Next

- **Sites on Frappe and ERPNext v15:** fixed item details not filling in, sign-in failing, item details not filling in, job card timers not starting, job card lists not loading, and reports not exporting to Excel or CSV. Changing item rows in many documents at once is no longer offered there, because v15 cannot do it. Tried on a throwaway v15 site.
- **Changing many documents at once** where a workflow is in use now reads the list's "allow edit" setting instead of showing an error.

## 0.2.0 • 2026-12-23

A new look, drawn from the web desk: white pages, no boxes, and colour only where it says something.

- **Home does one thing: it takes you somewhere.** Search and scanning at the top, your modules, and what you opened last.
- **New tab: Work.** A job you have running, what is assigned to you, and large buttons for job cards, production, stock, approvals, attendance and leads.
- **A running job stays in sight** on Home and Work, and its timer can be read from the machine.
- **Lists** are sorted into Today, Yesterday, Last 7 days and months, with the statuses as tabs.
- **Documents** are laid out like the desk: a small label over each value, and short fields side by side.
- **Forms** are calmer, with dates and amounts next to each other.
- **Modules** read like the desk's sidebar, with one button for everything new.
- **Dark mode and the largest text** were redrawn along with it.

## 0.1.0 • 2026-12-23

The first release anyone can install. ERP Mobile is a native Android app for your own ERPNext or Frappe v16 site.

### What it does

- **Your whole site.** Lists, documents, reports and dashboards come from your own DocTypes, so custom fields and permissions carry over.
- **The shop floor.** Job timers, output, material transfers, stock check, barcodes and QR codes.
- **The everyday desk actions.** Submit, cancel, amend, workflows, payments, email, print, tags, comments, files, assigning and sharing.
- **Several documents at once.** Hold one in a list, select more, then submit, approve, change a field, assign, tag, print, export or delete them together.
- **Items of a submitted order** can be changed: quantities, prices, dates, new and removed rows.
- **Without a connection**, what you opened stays readable and drafts are sent later. A newer copy on the server is never overwritten silently.
- **Updates from inside the app**, checked against this project's signature.

### Good to know

- This is an early release. It was tested with real saves on a throwaway ERPNext v16.64 server and by reading a live site. HR and CRM documents have had the least testing. [What has been tested](docs/VERIFICATION.md) is written down in full.
- It starts read only. **Profile → Allow changes** turns on editing, always within your own ERPNext permissions.
- Calendar, Kanban, Gantt and tree views, data import and scripts of your site's forms remain on the web.

The previews that led here follow below.

## 0.1.0 preview 4 • 2026-12-23

Two more things that needed the desk until now. Both were tried with real saves on a throwaway ERPNext v16 server.

- **Several documents at once.** Hold a document in a list, tap more of them or select all, then choose: submit, cancel, approve and other workflow steps, change a field, assign, tag, print as one PDF, export as CSV, or delete. The app says how many went through, and whatever did not stays selected.
- **Change the items of a submitted order**: quantities, prices, units, dates, new items and removed ones, in sales orders, purchase orders, quotations and supplier quotations. It is in the document's menu. If someone else changed the order meanwhile, nothing is overwritten.
- **Fixed**: an item in a quotation now gets the customer's own price.

## 0.1.0 preview 3 • 2026-12-23

No new design. This one is about doing everything the desk does, quickly, without falling over. Everything below was tried against a throwaway ERPNext v16 server.

- **New in a document's menu**: send by email with the PDF attached, tags, rename, hold, stop, close and reopen orders, share with a colleague, take people off a document, delete a file, mark your part as done.
- **New**: payments from invoices and orders, a work order from a bill of materials, saving the filters of a list under a name, quality inspections from delivery notes and invoices.
- **Offline drafts** are sent as soon as the connection is back. Open one again to go on editing. If someone changed the document meanwhile, choose between their copy and yours.
- **Nothing typed is lost** when Android closes the app: it is there again when you come back.
- **Searches are narrowed like in the desk**: only warehouses of the company, items that can be sold, batches of the item, and so on.
- **After an update**, the app says once what is new.
- **Faster**: form definitions are kept in the engine and documents load their parts side by side.
- **Fixed**: on a fresh sign-in, no quotation, order or invoice could be saved, because the exchange rate stayed empty.
- **Fixed**: reports read a filter that was off as on, and missed the shared filters of the "Trends" reports, the fiscal year and hidden defaults. All 195 reports of ERPNext v16 that need no special country or choice now run.
- **Fixed**: exporting a report that the server prepares in the background gave a broken Excel file.
- **Fixed**: a crash in Leads and deals for people without access to them.

## 0.1.0 preview 2 • 2026-12-22

A new design, a new name and forms that fill themselves in. The app is now **ERP Mobile**, for any ERPNext site.

- **New look, built from scratch** in Jetpack Compose: a home screen that follows your modules, calmer lists and documents, one accent colour, matching light and dark modes, and a logo of its own.
- **Documents read like a page**: the name and the amount first, only filled-in fields, names instead of codes, and everything linked or said about it in two tabs.
- **Forms fill themselves in.** A customer or supplier brings its price list, currency, address and taxes. An item brings its name, unit, price and warehouse. A product brings its bill of materials.
- **Missing something?** The form counts the required fields that are left and leads to the first one.
- **Shop floor**: job timers, output, materials and stock with large buttons at the bottom. The quantity made always starts empty.
- **Reports** with charts, sorting by any column, a total that stays in view, and filters taken from the report.
- **Search** shows amount, date and status, sorted by kind of document.
- **Text size and appearance** are yours to choose in Profile, on top of the phone's own settings.
- **Faster**: saved copies appear at once while fresh data loads.
- **Fixed**: documents would not open on sites that redirect addresses ending in a slash.
- **Fixed**: changing the item in a row kept the old item's name and price.
- **Fixed**: reports that are normally prepared in the background came back empty.
- MIT licence, a contributing guide, and photos taken only from the sample workshop.

## 0.1.0 preview • 2026-12-21

First integrated Android preview. It consolidates six development areas in one installable build.

- Native Android app with Rust authentication, configurable HTTPS site, OAuth PKCE, password and OTP, encrypted sessions and a signed update channel for configured releases.
- Workspace navigation, lists, search, form tabs, links, child data, offline samples and cached reads.
- Editing, document actions, mapping, attachment and workflow code behind a write gate. Debug builds keep it closed.
- Stock and manufacturing shortcuts, scanner, quality inspection and order views.
- Report tables, charts, PDF sharing, background checks, draft queue, HR and CRM shortcuts.
- Rust desktop tests, Android integration tests, separate distribution flavors, release automation and staff documentation.

See [verification](docs/VERIFICATION.md) for the test results and remaining release gates.
