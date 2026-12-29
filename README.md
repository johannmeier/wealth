# Wealth

[![License: PolyForm Noncommercial 1.0.0](https://img.shields.io/badge/License-PolyForm--Noncommercial--1.0.0-blue.svg)](https://polyformproject.org/licenses/noncommercial/1.0.0)

A personal wealth tracking application to manage and monitor your entire financial portfolio in one place.

## Features

### Securities
- Track exchange-traded securities (stocks, ETFs, bonds, funds, crypto, currencies)
- Record precious metal securities (e.g. gold ETCs with ISIN)
- Track other assets without automatic price updates (e.g. pension plans, employer contributions)
- A security with a Yahoo Finance symbol gets automatic price updates at startup and daily at 18:00, regardless of how it's classified
- Record date-based quantity snapshots per security and depot (e.g. when you buy or sell)
- Optionally record the ISIN and the German securities number (WKN); the list shows the WKN in front of the symbol
- Classified via [classification criteria](#classification-criteria)
- Sort the list by name, ISIN, WKN or symbol and other columns by clicking the column headers (ascending, descending, default order)
- Archive securities to hide them without losing history

**Security search (create form):**
- Search by name, ISIN or WKN — results are fetched live from Yahoo Finance
- ISIN is shown in the search results and auto-filled into the form
- Name, symbol and currency are filled in from the selected result
- If the criteria `Wertpapierart`, `Allocation`, `Ausschüttung` and `Kategorie` exist under these names, they are pre-selected too:
  - Bond-related keywords (Bond, Anleihe, Aggregate, Overnight, Money Market, …) with matching base currency → `Risikofrei`
  - "Acc" / "Accumul" → `Thesaurierend`; "Dist" / "Income" → `Ausschüttend`

### Classification Criteria
Securities and accounts are classified through a generic, self-managed criteria system instead of a fixed set of fields:
- Define your own criteria (**Settings → Manage Criteria**) with either a fixed list of values or free text (e.g. a "Country" criterion); they can be renamed and deleted at any time
- One criterion is built in and protected: Wittmann (Liquidität/Devisen, Edelmetalle, Unternehmen, Immobilien, Spezialanlagen), which applies to securities only
- Databases from earlier versions keep their former Index, Type, Asset Allocation and Distribution Policy classifications as ordinary, editable criteria
- Each criterion has a color assigned automatically (customizable), shown consistently on badges across the asset list, dashboard and criteria pages
- Custom criteria can be assigned to both securities and accounts
- All assigned criteria for a security or account are shown together in a single "Properties" badge column
- Badges of free-text criteria (e.g. "Index") on the start page and securities list open an overview of all holdings with that value: security, depot, quantity, value and total. The same overview is available in the Statistics menu, where the value can be selected

### Banks
- Manage banks as a central entity that groups accounts and depots
- View combined total (accounts + depots) per bank
- Sort the list by name, value or exemption order by clicking the column headers
- Expand each bank row to see its accounts and depots with individual values
- Assign or remove accounts and depots from the bank detail page
- Record the tax exemption order (Freistellungsauftrag, in EUR) granted to each bank; the edit form shows the total across all banks
- Deleting a bank is blocked while accounts or depots are still assigned to it
- Banks connected to BullionVault, Trade Republic, FinTS or eToro show a ↻ sync icon in the bank list for quick navigation to their sync page

### Accounts
- Track bank accounts with individual currencies
- Optionally assign an account to a bank
- Record date-based balance snapshots
- For jointly owned accounts, set an ownership share (see [Ownership Share](#ownership-share))
- Balances are displayed in your configured display currency with the native account currency shown below for reference
- Sorted alphabetically (case-insensitive) by bank, then account number; click a column header to sort differently
- "Last changed" column shows the date of the most recent balance entry, highlighted in green when it's today
- Custom classification criteria can be assigned, same as securities

### Depots (Portfolios)
- Group securities into depots
- Optionally assign a depot to a bank
- View current holding value per depot
- Record date-based quantity entries per security and depot
- ISIN and WKN are shown next to the security name; positions are sorted by ISIN by default
- Sort positions by clicking the column headers; the choice is remembered per depot
- For jointly owned depots, set an ownership share (see [Ownership Share](#ownership-share))
- Sorted alphabetically (case-insensitive) by bank, then depot name; click a column header to sort differently
- "Last changed" column shows the date of the most recent quantity entry, highlighted in green when it's today

### Ownership Share
Accounts, depots and FinTS connections have an optional "Ownership share %" field for jointly owned assets (e.g. 50 for a joint account). The share is applied when a balance or quantity is saved, whether entered manually, imported from CSV or fetched by a sync — enter the full reported amount. Entries already saved are not changed. A share set on a FinTS connection is also applied to the accounts and depots already assigned to that bank.

### Navigation
- Row actions are collected in a ☰ actions menu in each table
- Following a depot link from the start page, the securities list, the statistics or an index overview highlights the chosen entry on the depot positions page
- Where a depot name does not reveal its bank, the bank is shown in parentheses
- After working on an entry and returning to the securities list, depot list, depot positions, start page, statistics or index overview, that row is highlighted and scrolled into view

### Update Mode
An "Update" / "View" mode switch in the navbar helps track your daily update routine:
- In "Update" mode, a checkbox appears next to every account and depot
- Positions already updated today are pre-checked automatically
- Checked state is kept while you navigate (e.g. to edit a balance and back)
- Once everything is checked — or the mode is switched back manually — it returns to "View" mode and the checkmarks reset

### Physical Coins & Precious Metals
- Track physical gold, silver and platinum coins separately from securities
- Enter weight in grams per coin — the app converts to troy ounces automatically
- Record date-based quantity history per coin (e.g. when you buy or sell physical coins)
- Optionally link a coin to a security to use that security's price as the EUR/oz rate
- Without a linked security, the coin is priced via a shared spot-price security for its metal (the same one automatic BullionVault sync creates) if one exists in your data
- Group coins by name and metal for a clear overview; the groups can be sorted by clicking the column headers
- Assign coins to depots

### Statistics
The statistics menu lists one entry per classification criterion (system and custom), each grouping positions by that criterion's values and showing total wealth, individual position percentages, and a pie chart. Expanded groups link to the depots and accounts holding each position. Positions without a value for the selected criterion — e.g. accounts under a security-only system criterion — fall into a shared "No Value" group.

### Wealth History
Monthly chart and table showing how total wealth developed over time, broken down into securities, accounts and coins. Values are calculated using recorded historical prices and quantities for each month-end date.

### Price History
The price of each security is saved on every price refresh and on the 1st of every month. The price history is viewable per security, where you can also add and delete prices manually. A manually entered price becomes the current price unless a newer entry exists.

If a live price cannot be fetched (e.g. Yahoo Finance is temporarily unavailable), current-value calculations fall back to the most recently saved historical price instead of treating the position as valueless.

### Currency Conversion
All values are stored and calculated in EUR internally. Exchange rates for non-EUR securities are fetched automatically from Yahoo Finance. The display currency can be set freely — see [Settings](#settings) below.

---

## Automatic Sync

All sync and import functions are collected in the **Import** menu, next to **Settings** in the navbar.

### BullionVault
Navigate to **Import → BullionVault** to set up the automatic sync. Enter your BullionVault username and password (the password is never stored). On each sync the app:
- Creates a bank, currency accounts and vault depots (one per location) on first run
- Updates cash balances and precious metal holdings in troy ounces
- Shows a table of changed positions with old and new quantities

Metal classification (Gold, Silver, Platinum) and vault location (e.g. Zurich, London) are read directly from the BullionVault API. Weights are returned in kilograms and converted to troy ounces automatically.

### Trade Republic
Navigate to **Import → Trade Republic** to set up the automatic sync. The integration uses Trade Republic's unofficial API and requires a two-step authentication (phone number + PIN → SMS OTP).

**AWS WAF token (one-time setup):**  
Trade Republic blocks automated logins without a valid browser cookie. You need to obtain the `aws-waf-token` cookie once from Chrome DevTools:
1. Open Chrome → go to `https://app.traderepublic.com/login`
2. Open DevTools (F12) → Application → Cookies → `https://app.traderepublic.com`
3. Copy the value of `aws-waf-token` and paste it into the WAF token field in the app

The token is valid for days to weeks and only needs to be refreshed when logins start failing.

**Sync process:**
1. Enter your phone number and PIN → click *Request OTP*
2. Enter the 6-digit code from the SMS → click *Sync*

On each sync the app:
- Creates a bank, cash account and securities depot on first run
- Updates the EUR cash balance
- Updates depot positions by ISIN; new securities are enriched via Yahoo Finance (name, symbol, currency)
- If a security with the same ISIN already exists (active or archived), it is reused rather than duplicated
- Shows a table of changed positions with old and new quantities

The PIN is never stored. The session token is not stored.

### Interactive Brokers
Navigate to **Import → Interactive Brokers**. The sync uses the Flex Web Service:
1. In the IBKR Client Portal, open Reports → Flex Queries
2. Create a Flex Query with the "Cash Report" and "Open Positions" sections (positions identified by ISIN)
3. Generate a token under Reports → Flex Web Service
4. Enter the token and Query ID in the app

On each sync the app creates a bank, accounts and depot on first run, then updates cash balances and positions. The token is stored to allow later syncs.

### eToro
Navigate to **Import → eToro**. The sync uses the eToro public API and only reads:
1. At eToro (verified account), open Settings → Trading → API Key Management and create a key with permission "Read" for the "Real" environment
2. Enter the Public API Key and the Private Key in the app, and optionally choose an existing bank

On each sync the app updates the cash (USD account, including money not yet invested by copy trading) and the securities you really own, including copied positions. CFDs, leveraged and short positions are not imported; they are listed as skipped. eToro provides no ISIN, so securities are matched by symbol and name; unmatched ones can be assigned on the same page. Cryptocurrencies are kept in your display currency (e.g. BTC-EUR), or in USD if there is no quote in it; existing ones are switched on the next sync. The Private Key is never stored and has to be entered on every sync. The Public API Key is stored unencrypted in the database.

### FinTS (DKB, Norisbank, Consorsbank)
Navigate to **Import → FinTS** to fetch account balances and depot holdings via FinTS/HBCI. Access is read-only: no transfers or orders are possible.
1. Add a bank connection (BLZ, FinTS server URL, optional TAN method); suggested values are offered for the three banks — check them before first use
2. Optionally link it to an existing bank, otherwise one is created on the first sync
3. Start the sync with your user ID and PIN, and confirm with a TAN or in your banking app if the bank asks for it

The PIN is never stored; the user ID is saved per connection to pre-fill the next sync. Connections can be deleted from the actions menu.

---

## CSV Import

### Supported formats
| Bank | Format | Encoding | Delimiter |
|------|--------|----------|-----------|
| DKB | Depot export (labeled "Wertpapierbestand" in DKB online banking) | UTF-8 | Semicolon |
| FondsDepotBank | Depot export | ISO-8859-1 | Semicolon |
| Consorsbank | Depot overview ("Kompakt" view) | UTF-8 | Semicolon |

### How to import
1. Export your depot positions as CSV from the bank's web interface
2. In the app, use **Import → DKB (depot from file)** or **Import → Consorsbank (depot from file)**; for FondsDepotBank pick the depot in the **Import** menu
3. Select the format and upload the file

The format is pre-selected automatically based on the depot or bank name. After the import a table shows which positions changed and by how much. Existing securities are matched by ISIN; new securities are enriched via Yahoo Finance. Only quantities that actually changed are written to the database.

Depots have an optional **depot number**. The Consorsbank export contains the depot number, so the import refuses a depot with a different number (a depot without one takes the number over; a depot named with a different number is refused too). Under **Import → Consorsbank (depot from file)** the depot is picked by that number, or created together with the bank "Consorsbank" if neither exists yet.

The Consorsbank export contains no ISIN, so its positions are matched by WKN. An unknown WKN is resolved to an ISIN via onvista; a security with that ISIN gets the WKN assigned, and if there is none, it is created from the ISIN. If no ISIN can be found, the position is listed as skipped rather than guessed — enter the WKN on the existing security (edit security → WKN) and import again.

---

## Settings
All preferences are stored as cookies and persist across sessions.

| Setting | Options |
|---------|---------|
| Language | German, English |
| Color Scheme | Light, Dark, System |
| Display Currency | Any 3-letter ISO currency code (e.g. EUR, USD, GBP, CHF) |

When a non-EUR display currency is selected, the exchange rate is fetched on demand and all monetary values are converted automatically. Account balances always show both the display currency amount and the native account currency below it.

---

## Updates
The app checks GitHub for a newer release at startup and daily at 09:00. If there is one, a badge appears next to **Info** in the **Settings** menu and the Info page offers a download link. Nothing is downloaded or installed automatically.

---

## Requirements

- Java 21 or later
- Maven 3.x (only needed to build from source)

---

## Build & Run

**Run directly with Maven:**
```bash
mvn spring-boot:run
```

**Build a standalone JAR:**
```bash
mvn package
java -jar target/wealth-*.jar
```

The application starts on **http://localhost:8080** and opens automatically in your default browser (once per process start).

**First launch:** A dialog (or console prompt in headless mode) asks for a name to identify the database file. This name is saved and reused on subsequent starts.

---

## Data Storage

The database and configuration file are stored in a platform-specific directory:

| Platform | Location |
|----------|----------|
| Windows | `%APPDATA%\Wealth\` |
| macOS | `~/Library/Application Support/Wealth/` |
| Linux | `$XDG_CONFIG_HOME/wealth/` or `~/.config/wealth/` |

### Database Management
**Settings → Switch Database** lets you:
- See all databases found in the data directory and switch between them
- Create a new named database
- Set a custom absolute path to an H2 database file outside the standard directory, taking priority over the name-based database; leave it empty to revert

Switching, creating, or setting a custom path shuts down the application — restart it to continue with the new database. The shutdown page automatically returns to the app once it's back up.

---

## Precious Metals — Yahoo Finance Symbols

For exchange-traded precious metal securities, use the following Yahoo Finance symbols:

| Metal    | Symbol | Unit         | Currency |
|----------|--------|--------------|----------|
| Gold     | GC=F   | Troy oz (31.1035 g) | USD |
| Silver   | SI=F   | Troy oz      | USD      |
| Platinum | PL=F   | Troy oz      | USD      |

**How to set up a precious metal security:**
1. Create a new security manually (without search)
2. Enter name (e.g. *Gold*), symbol `GC=F`, currency `USD`
3. Record holdings in troy ounces (`1 g = 0.03215 oz`)

Any security with a symbol gets automatic price updates — classification is independent and purely informational.

The app converts the USD spot price to EUR automatically using the current exchange rate.

For **physical coins**, use the dedicated Coins section instead — weight is entered in grams per coin and the app handles the troy ounce conversion internally.

---

## Pricing
All features are free to use, including physical coin management, custom classification criteria and the Wittmann criterion. No license key is needed.

---

## License

[PolyForm Noncommercial 1.0.0](https://polyformproject.org/licenses/noncommercial/1.0.0) — free to use, modify and share for any noncommercial purpose (personal use, private study, hobby projects, evaluation, …). Commercial use requires a separate agreement with the author.

**Author:** Wolfgang Schneider
