package de.findesk.viewmodel

import de.findesk.TestData
import de.findesk.TestDatabase
import de.findesk.banking.AccountSnapshot
import de.findesk.banking.BankingInteraction
import de.findesk.banking.BankingService
import de.findesk.banking.FinTSClient
import de.findesk.banking.FinTSConnection
import de.findesk.banking.FinTSGateway
import de.findesk.banking.TransferOrder
import de.findesk.i18n.AppLanguage
import de.findesk.i18n.AppStrings
import de.findesk.i18n.StringKey
import de.findesk.i18n.Translations
import de.findesk.model.Direction
import de.findesk.repository.AccountGroupRepositoryImpl
import de.findesk.repository.AccountRepositoryImpl
import de.findesk.repository.AuditLogRepositoryImpl
import de.findesk.repository.MAX_BANK_NAME_LENGTH
import de.findesk.ui.components.accountLabel
import de.findesk.util.Formats
import de.findesk.util.GroupKey
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.math.BigDecimal
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ViewModelsTest {
    private lateinit var data: TestData
    private val today = LocalDate.of(2026, 3, 20)
    private var account = 0
    private var food = 0

    @TempDir
    lateinit var tmp: File

    @BeforeEach
    fun setup() {
        TestDatabase.init()
        data = TestData()
        account = data.account(balance = "1500.00")
        food = data.category("Food", color = "#4CAF50")
        val tax = data.category("Spenden", taxRelevant = true)
        data.txn(account, LocalDate.of(2026, 3, 2), "-30.00", partner = "REWE", categoryId = food)
        data.txn(account, LocalDate.of(2026, 3, 5), "-20.00", partner = "Kiosk")
        data.txn(account, LocalDate.of(2026, 3, 1), "2500.00", partner = "Employer")
        data.txn(account, LocalDate.of(2026, 1, 15), "-100.00", partner = "UNICEF", categoryId = tax)
    }

    @Test
    fun `dashboard separates income from expenses (regression)`() = runBlocking {
        val vm = DashboardViewModel(today = { today })
        vm.loadDashboard().join()
        val s = vm.state.value

        assertNull(s.error)
        assertEquals(BigDecimal("1500.00"), s.totalBalance)
        assertEquals(BigDecimal("2500.00"), s.monthlyIncome)
        assertEquals(BigDecimal("50.00"), s.monthlyExpenses)
        assertEquals(2, s.uncategorizedCount, "Kiosk and the uncategorized salary")
        assertEquals(listOf("Food", "Uncategorized"), s.expensesByCategory.map { it.label })
        assertEquals("#4CAF50", s.expensesByCategory.first().color)
        // Uncategorized is always neutral grey, never a palette colour a category could also have
        assertEquals(DashboardViewModel.UNCATEGORIZED_COLOR, s.expensesByCategory.last().color)
        assertEquals(listOf("Spenden"), s.taxDeductionsByCategory.map { it.label })
        assertEquals(6, s.lastMonths.size)
        assertEquals(BigDecimal("100.00"), s.lastMonths.first { it.month == 1 }.expenses)
        vm.close()
    }

    @Test
    fun `transactions filters apply and category filter is honoured`() = runBlocking {
        val vm = TransactionsViewModel(today = { today })
        vm.loadTransactions().join()
        assertEquals(3, vm.state.value.transactions.size, "this month")

        vm.updateDirection(Direction.EXPENSES).join()
        assertEquals(2, vm.state.value.transactions.size)

        vm.updateCategoryFilter(CategoryFilter.Only(food)).join()
        assertEquals(listOf("REWE"), vm.state.value.transactions.map { it.partnerName })

        vm.updateCategoryFilter(CategoryFilter.None).join()
        assertEquals(listOf("Kiosk"), vm.state.value.transactions.map { it.partnerName })

        vm.updateCategoryFilter(CategoryFilter.Any).join()
        vm.updatePeriod(Period.THIS_YEAR).join()
        vm.updateSearchQuery("unic").join()
        assertEquals(listOf("UNICEF"), vm.state.value.transactions.map { it.partnerName })
        vm.close()
    }

    @Test
    fun `manual transaction gets auto-categorized and an identical one waits for confirmation`() = runBlocking {
        data.ruleRepo.create("edeka", food)
        val vm = TransactionsViewModel(today = { today })
        vm.addManualTransaction(account, today, BigDecimal("-12.34"), "EDEKA Center", null, null).join()
        val added = vm.state.value.transactions.first { it.partnerName == "EDEKA Center" }
        assertEquals("Food", added.categoryName)

        vm.addManualTransaction(account, today, BigDecimal("-12.34"), "EDEKA Center", null, null).join()
        assertEquals(1, vm.state.value.transactions.count { it.partnerName == "EDEKA Center" }, "not added before confirming")
        assertEquals(BigDecimal("-12.34"), vm.state.value.pendingDuplicate?.amount)

        vm.dismissDuplicate()
        assertNull(vm.state.value.pendingDuplicate)
        assertEquals(1, vm.state.value.transactions.count { it.partnerName == "EDEKA Center" })
        vm.close()
    }

    @Test
    fun `a manually added booking is never marked new`() = runBlocking {
        val vm = TransactionsViewModel(today = { today })
        vm.addManualTransaction(account, today, BigDecimal("-12.34"), "EDEKA Center", null, null).join()

        assertTrue(data.transactionRepo.findItems().none { it.isNew }, "the user just made it, so it is already read")
        assertTrue(data.transactionRepo.countNew().isEmpty())
        vm.close()
    }

    @Test
    fun `a confirmed identical manual entry is added as a second booking`() = runBlocking {
        val vm = TransactionsViewModel(today = { today })
        repeat(2) { vm.addManualTransaction(account, today, BigDecimal("-3.50"), "Café", "Coffee", null).join() }

        vm.confirmDuplicate()!!.join()

        val coffees = vm.state.value.transactions.filter { it.partnerName == "Café" }
        assertEquals(2, coffees.size)
        assertNull(vm.state.value.pendingDuplicate)
        assertNull(vm.state.value.error)
        assertEquals(2, data.transactionRepo.findAll().filter { it.partnerName == "Café" }.map { it.hash }.distinct().size, "each entry has its own hash")
        assertNull(vm.confirmDuplicate(), "nothing left to confirm")
        vm.close()
    }

    @Test
    fun `show all from a partner clears the narrowing filters`() = runBlocking {
        val other = data.account(iban = "DE44500105175407324931", balance = "0")
        data.txn(other, LocalDate.of(2025, 11, 3), "-12.00", partner = "REWE")
        val vm = TransactionsViewModel(today = { today })
        vm.start().join()
        vm.updateDirection(Direction.INCOME).join()
        vm.updateAccountFilter(account).join()

        vm.showPartner("REWE").join()

        val s = vm.state.value
        assertEquals(listOf("REWE", "REWE"), s.transactions.map { it.partnerName }, "this month and last year, both accounts")
        assertEquals(Period.ALL, s.period)
        assertEquals(Direction.ALL, s.direction)
        assertNull(s.accountId)
        vm.close()
    }

    @Test
    fun `the manual duplicate check is per account`() = runBlocking {
        val other = data.account(iban = "DE44500105175407324931", balance = "0")
        val vm = TransactionsViewModel(today = { today })
        vm.addManualTransaction(account, today, BigDecimal("-4.50"), "Bäckerei", "Brötchen", null).join()

        // The same booking on another account is a different booking
        vm.addManualTransaction(other, today, BigDecimal("-4.50"), "Bäckerei", "Brötchen", null).join()
        assertNull(vm.state.value.pendingDuplicate)
        assertEquals(2, data.transactionRepo.findItems().count { it.partnerName == "Bäckerei" })

        // Typed again on the first account, even with stray spaces, it is caught
        vm.addManualTransaction(account, today, BigDecimal("-4.5"), " Bäckerei ", "Brötchen ", null).join()
        assertEquals(account, vm.state.value.pendingDuplicate?.accountId)
        assertEquals(2, data.transactionRepo.findItems().count { it.partnerName == "Bäckerei" })
        vm.close()
    }

    @Test
    fun `statement import previews, picks the account from the file and imports`() = runBlocking {
        val other = data.account(iban = "DE44500105175407324931", balance = "0")
        val csv = File(tmp, "ing.csv").apply {
            writeText(
                "IBAN;DE44 5001 0517 5407 3249 31\n\nBuchung;Valuta;Auftraggeber/Empfänger;Buchungstext;Verwendungszweck;Saldo;Währung;Betrag;Währung\n" +
                    "02.10.2025;02.10.2025;Stadtwerke;Lastschrift;Strom;80,00;EUR;-20,00;EUR\n",
            )
        }
        val vm = TransactionsViewModel(today = { today })
        vm.loadTransactions().join()
        vm.openImport(csv).join()

        val preview = vm.state.value.importPreview!!
        assertEquals(other, preview.accountId, "matched by the IBAN in the file")
        assertEquals(1, preview.entries.single().statement.bookings.size)
        assertEquals(0, data.transactionRepo.findItems().count { it.partnerName == "Stadtwerke" }, "nothing stored before confirming")

        vm.confirmImport(updateBalance = true).join()
        assertNull(vm.state.value.importPreview)
        assertEquals(Period.ALL, vm.state.value.period, "imported history is visible even if older than this month")
        assertEquals(listOf("Stadtwerke"), vm.state.value.transactions.map { it.partnerName })
        assertEquals(BigDecimal("80.00"), data.accountRepo.findAllItems().first { it.id == other }.balance)
        vm.close()
    }

    @Test
    fun `running balance column shows for one checking account and hides for all or a depot`() = runBlocking {
        val vm = TransactionsViewModel(today = { today })
        vm.start(accountId = account).join()
        assertNotNull(vm.state.value.balances, "a single checking account shows the column")
        assertEquals(BigDecimal("1500.00"), vm.state.value.currentBalance)

        vm.start().join()
        assertNull(vm.state.value.balances, "All accounts never shows it")
        assertNull(vm.state.value.currentBalance)

        val depotBank = data.bankAccessRepo.create("Depot Bank", "12345678", "", "depot-user").id.value
        val depot = data.accountRepo.create(depotBank, "DE02120300000000202051", balance = BigDecimal("5000.00"), accountType = "depot").id.value
        vm.start(accountId = depot).join()
        assertNull(vm.state.value.balances, "a depot's balance is a market value, not the sum of its bookings")
        vm.close()
    }

    /** A second account with its own booking, in a type group the main account isn't in. */
    private fun savingsAccountWithBooking(): Int {
        val savings = data.accountRepo.create(
            data.bankAccessRepo.create("Savings Bank", "12345678", "", "savings-user").id.value,
            "DE44500105175407324931",
            accountType = "savings",
        ).id.value
        data.txn(savings, LocalDate.of(2026, 3, 3), "-11.00", partner = "Savings booking")
        return savings
    }

    /** A booking only a bank sync creates: unread until its account is opened. */
    private fun newBooking(accountId: Int, amount: String, partner: String, day: Int = 3): Int = data.transactionRepo.create(
        accountId = accountId,
        date = LocalDate.of(2026, 3, day),
        amount = BigDecimal(amount),
        partnerName = partner,
        hash = "new-$accountId-$partner-$day",
        isNew = true,
    ).id.value

    @Test
    fun `selecting a group filters to its accounts and an empty custom group shows none`() = runBlocking {
        savingsAccountWithBooking()
        val vm = TransactionsViewModel(today = { today })
        vm.start().join()
        vm.updatePeriod(Period.ALL).join()

        vm.selectAccounts(AccountSelection.Group(GroupKey.Type("savings"))).join()
        assertEquals(listOf("Savings booking"), vm.state.value.transactions.map { it.partnerName })

        vm.selectAccounts(AccountSelection.Group(GroupKey.Type("checking"))).join()
        assertEquals(setOf("REWE", "Kiosk", "Employer", "UNICEF"), vm.state.value.transactions.map { it.partnerName }.toSet())

        val empty = AccountGroupRepositoryImpl().create("Empty")
        vm.loadTransactions().join()
        vm.selectAccounts(AccountSelection.Group(GroupKey.Custom(empty.id))).join()
        assertTrue(vm.state.value.transactions.isEmpty(), "an empty custom group shows no bookings")
        vm.close()
    }

    @Test
    fun `the account selection persists and a new view model restores it`() = runBlocking {
        savingsAccountWithBooking()
        val vm = TransactionsViewModel(today = { today })
        vm.start().join()
        vm.selectAccounts(AccountSelection.Group(GroupKey.Type("savings"))).join()
        vm.close()

        val restored = TransactionsViewModel(today = { today })
        restored.start().join()
        assertEquals(AccountSelection.Group(GroupKey.Type("savings")), restored.state.value.selection)
        assertEquals(listOf("Savings booking"), restored.state.value.transactions.map { it.partnerName })
        restored.close()
    }

    @Test
    fun `the panel selection is shared between Accounts and Transactions`() = runBlocking {
        savingsAccountWithBooking()
        val accounts = AccountsViewModel()
        accounts.loadAccounts().join()
        accounts.selectAccounts(AccountSelection.Group(GroupKey.Type("savings"))).join()
        accounts.close()

        val transactions = TransactionsViewModel(today = { today })
        transactions.start().join()
        assertEquals(AccountSelection.Group(GroupKey.Type("savings")), transactions.state.value.selection, "Transactions opens with the group picked on Accounts")
        transactions.selectAccounts(AccountSelection.Account(account)).join()
        transactions.close()

        val back = AccountsViewModel()
        back.loadAccounts().join()
        assertEquals(AccountSelection.Account(account), back.state.value.selection, "and Accounts with the account picked on Transactions")
        assertEquals(setOf(account), visibleAccounts(back.state.value.selection, back.state.value.groups))
        back.close()
    }

    @Test
    fun `selecting an account on Accounts keeps its new bookings unread`() = runBlocking {
        newBooking(account, "-12.00", "Fresh")
        val vm = AccountsViewModel()
        vm.loadAccounts().join()
        vm.selectAccounts(AccountSelection.Account(account)).join()
        vm.loadAccounts().join()

        assertEquals(mapOf(account to 1), data.transactionRepo.countNew(), "only Transactions shows bookings, so only it marks them read")
        assertEquals(1, vm.state.value.accounts.first { it.id == account }.newCount)
        vm.close()
    }

    @Test
    fun `group actions on Accounts change the database and write one audit entry each`() = runBlocking {
        val audit = AuditLogRepositoryImpl()
        val vm = AccountsViewModel()
        vm.loadAccounts().join()

        vm.createGroup("Reisen").join()
        val group = vm.state.value.customGroups.single()
        vm.createGroup("Haushalt").join()
        vm.renameGroup(group.id, "Urlaub").join()
        vm.moveGroup(group.id, up = false).join()
        vm.moveAccountToGroup(account, group.id).join()
        assertEquals(listOf("Haushalt", "Urlaub"), vm.state.value.customGroups.map { it.name })
        assertEquals(group.id, vm.state.value.accounts.first { it.id == account }.groupId)
        assertEquals(listOf(account), vm.state.value.groups.first { it.key == GroupKey.Custom(group.id) }.accounts.map { it.id })

        vm.selectAccounts(AccountSelection.Group(GroupKey.Custom(group.id))).join()
        vm.deleteGroup(group.id).join()
        assertEquals(AccountSelection.All, vm.state.value.selection, "deleting the selected group falls back to All")
        assertEquals("all", de.findesk.repository.SettingsRepositoryImpl().getValue(AccountPanelSettings.KEY_SELECTION))
        assertEquals(null, vm.state.value.accounts.first { it.id == account }.groupId, "its account returns to the type group")

        vm.createGroup("  ").join()
        assertEquals(AppStrings[StringKey.ErrorNameRequired], vm.state.value.error)

        assertEquals(2, audit.findByAction("CREATE_ACCOUNT_GROUP").size)
        assertEquals(1, audit.findByAction("RENAME_ACCOUNT_GROUP").size)
        assertEquals(1, audit.findByAction("REORDER_ACCOUNT_GROUP").size)
        assertEquals(1, audit.findByAction("MOVE_ACCOUNT_TO_GROUP").size)
        assertEquals(1, audit.findByAction("DELETE_ACCOUNT_GROUP").size)
        vm.close()
    }

    @Test
    fun `visible accounts follow the selection`() {
        val other = data.account(iban = "DE44500105175407324931", balance = "0")
        val empty = AccountGroupRepositoryImpl().create("Leer").id
        val items = data.accountRepo.findAllItems()
        val groups = de.findesk.util.group(items, AccountGroupRepositoryImpl().findAllItems(), "EUR")

        assertNull(visibleAccounts(AccountSelection.All, groups), "All shows every account")
        assertEquals(setOf(other), visibleAccounts(AccountSelection.Account(other), groups))
        assertEquals(setOf(account, other), visibleAccounts(AccountSelection.Group(GroupKey.Type("checking")), groups))
        assertEquals(emptySet<Int>(), visibleAccounts(AccountSelection.Group(GroupKey.Custom(empty)), groups), "an empty group shows nothing")
        assertEquals(emptySet<Int>(), visibleAccounts(AccountSelection.Group(GroupKey.Type("depot")), groups), "a vanished group shows nothing, not everything")
    }

    @Test
    fun `collapsed groups persist and a refresh never undoes a toggle`() = runBlocking {
        savingsAccountWithBooking()
        val vm = TransactionsViewModel(today = { today })
        vm.start().join()
        vm.toggleCollapsed(GroupKey.Type("savings")).join()
        vm.loadTransactions().join()
        assertEquals(setOf("type:savings"), vm.state.value.collapsed, "a refresh keeps the toggled state")
        vm.close()

        val restored = TransactionsViewModel(today = { today })
        restored.start().join()
        assertEquals(setOf("type:savings"), restored.state.value.collapsed)
        restored.toggleCollapsed(GroupKey.Type("savings")).join()
        assertTrue(restored.state.value.collapsed.isEmpty())
        restored.close()
    }

    @Test
    fun `a stored account selection whose account was deleted falls back to all`() = runBlocking {
        val vm = TransactionsViewModel(today = { today })
        vm.start().join()
        vm.selectAccounts(AccountSelection.Account(account)).join()
        data.accountRepo.deleteWithTransactions(account)

        val restored = TransactionsViewModel(today = { today })
        restored.start().join()
        assertEquals(AccountSelection.All, restored.state.value.selection)
        restored.close()
    }

    @Test
    fun `start with an account overrides the stored selection`() = runBlocking {
        savingsAccountWithBooking()
        val vm = TransactionsViewModel(today = { today })
        vm.start().join()
        vm.selectAccounts(AccountSelection.Group(GroupKey.Type("savings"))).join()
        vm.close()

        val restored = TransactionsViewModel(today = { today })
        restored.start(accountId = account).join()
        assertEquals(AccountSelection.Account(account), restored.state.value.selection)
        assertEquals(account, restored.state.value.accountId)
        restored.close()
    }

    @Test
    fun `the balance column shows for an account selection and hides for a group`() = runBlocking {
        val vm = TransactionsViewModel(today = { today })
        vm.start().join()
        vm.selectAccounts(AccountSelection.Account(account)).join()
        assertNotNull(vm.state.value.balances, "a single account shows the column")

        vm.selectAccounts(AccountSelection.Group(GroupKey.Type("checking"))).join()
        assertNull(vm.state.value.balances, "a group hides it")
        assertNull(vm.state.value.accountId)
        vm.close()
    }

    @Test
    fun `the balance chart spans the shown period, clamped to today, and ends at the account balance`() = runBlocking {
        val vm = TransactionsViewModel(today = { today })
        vm.start(accountId = account).join()
        vm.updatePeriod(Period.THIS_MONTH).join()

        val chart = vm.state.value.balanceChart
        assertNotNull(chart, "a single checking account shows the chart")
        assertEquals(LocalDate.of(2026, 3, 1), chart!!.first().first, "starts at the period's start")
        assertEquals(today, chart.last().first, "ends at today, not the month's end")
        assertEquals(20, chart.size)
        assertEquals(BigDecimal("1500.00"), chart.last().second, "the last value is the balance after today's bookings")
        vm.close()
    }

    @Test
    fun `a text search never changes the balance chart`() = runBlocking {
        val vm = TransactionsViewModel(today = { today })
        vm.start(accountId = account).join()
        vm.updatePeriod(Period.THIS_MONTH).join()
        val before = vm.state.value.balanceChart
        assertNotNull(before)

        vm.updateSearchQuery("rewe").join()

        assertEquals(listOf("REWE"), vm.state.value.transactions.map { it.partnerName })
        assertEquals(before, vm.state.value.balanceChart, "the chart shows the account balance, not the filtered rows")
        vm.close()
    }

    @Test
    fun `All accounts, a group and a depot show no balance chart`() = runBlocking {
        val vm = TransactionsViewModel(today = { today })
        vm.start().join()
        assertNull(vm.state.value.balanceChart, "All accounts")

        vm.selectAccounts(AccountSelection.Account(account)).join()
        assertNotNull(vm.state.value.balanceChart, "one non-depot account shows it")

        vm.selectAccounts(AccountSelection.Group(GroupKey.Type("checking"))).join()
        assertNull(vm.state.value.balanceChart, "a group hides it")

        val depotBank = data.bankAccessRepo.create("Depot Bank", "12345678", "", "depot-user").id.value
        val depot = data.accountRepo.create(depotBank, "DE02120300000000202051", balance = BigDecimal("5000.00"), accountType = "depot").id.value
        vm.start(accountId = depot).join()
        assertNull(vm.state.value.balanceChart, "a depot's balance is a market value, not the sum of its bookings")
        vm.close()
    }

    @Test
    fun `the collapsed balance chart persists and a refresh never undoes a toggle`() = runBlocking {
        val vm = TransactionsViewModel(today = { today })
        vm.start(accountId = account).join()
        assertFalse(vm.state.value.chartCollapsed)

        vm.toggleChart().join()
        assertTrue(vm.state.value.chartCollapsed)
        vm.loadTransactions().join()
        assertTrue(vm.state.value.chartCollapsed, "a refresh keeps the toggled state")
        vm.close()

        val restored = TransactionsViewModel(today = { today })
        restored.start(accountId = account).join()
        assertTrue(restored.state.value.chartCollapsed, "the collapsed chart is restored")
        restored.toggleChart().join()
        assertFalse(restored.state.value.chartCollapsed)
        restored.close()
    }

    @Test
    fun `opening an account clears its unread count but keeps its bookings bold`() = runBlocking {
        val fresh = newBooking(account, "-12.00", "Fresh")
        assertEquals(mapOf(account to 1), data.transactionRepo.countNew())

        val vm = TransactionsViewModel(today = { today })
        vm.start(accountId = account).join()

        assertTrue(fresh in vm.state.value.boldIds, "the freshly imported booking stays bold")
        assertTrue(data.transactionRepo.countNew().isEmpty(), "opening the account marks it read in the database")
        assertEquals(0, vm.state.value.accounts.first { it.id == account }.newCount, "the panel badge drops to zero")
        assertNull(vm.state.value.error)
        vm.close()
    }

    @Test
    fun `a new booking dated last month stays bold after opening the account`() = runBlocking {
        val late = data.transactionRepo.create(
            accountId = account,
            date = LocalDate.of(2026, 2, 27),
            amount = BigDecimal("-8.00"),
            partnerName = "Late",
            hash = "new-late",
            isNew = true,
        ).id.value

        val vm = TransactionsViewModel(today = { today })
        vm.start().join()
        vm.selectAccounts(AccountSelection.Account(account)).join()
        assertTrue(vm.state.value.transactions.none { it.id == late }, "this month's list doesn't show it")
        assertTrue(data.transactionRepo.countNew().isEmpty(), "opening the account clears it anyway")

        vm.updatePeriod(Period.ALL).join()
        assertTrue(vm.state.value.transactions.any { it.id == late })
        assertTrue(late in vm.state.value.boldIds, "it was captured before the clear, so it is still shown as new")
        vm.close()
    }

    @Test
    fun `selecting another account replaces the bold bookings`() = runBlocking {
        val other = data.account(iban = "DE44500105175407324931", balance = "0")
        val first = newBooking(account, "-12.00", "Fresh")
        val second = newBooking(other, "-3.00", "OtherFresh")

        val vm = TransactionsViewModel(today = { today })
        vm.start(accountId = account).join()
        assertEquals(setOf(first), vm.state.value.boldIds)

        vm.selectAccounts(AccountSelection.Account(other)).join()
        assertEquals(setOf(second), vm.state.value.boldIds, "a changed selection replaces the bold set, it never accumulates")
        assertTrue(data.transactionRepo.countNew().isEmpty(), "the newly opened account is read too")
        vm.close()
    }

    @Test
    fun `all accounts and groups never clear the counter automatically`() = runBlocking {
        val accountNew = newBooking(account, "-12.00", "Fresh")
        val other = data.account(iban = "DE44500105175407324931", balance = "0")
        val otherNew = newBooking(other, "-3.00", "OtherFresh")

        val vm = TransactionsViewModel(today = { today })
        vm.loadTransactions().join()
        vm.updatePeriod(Period.ALL).join()

        assertEquals(mapOf(account to 1, other to 1), data.transactionRepo.countNew(), "the default All view clears nothing")
        assertEquals(setOf(accountNew, otherNew), vm.state.value.boldIds)
        assertEquals(2, vm.state.value.accounts.sumOf { it.newCount }, "All accounts and each account show their count")

        vm.selectAccounts(AccountSelection.Group(GroupKey.Type("checking"))).join()
        assertEquals(mapOf(account to 1, other to 1), data.transactionRepo.countNew(), "selecting a group clears nothing either")
        vm.close()
    }

    @Test
    fun `markRead clears a group's accounts and All clears everything`() = runBlocking {
        val accountNew = newBooking(account, "-12.00", "Fresh")
        val other = data.account(iban = "DE44500105175407324931", balance = "0")
        val otherNew = newBooking(other, "-3.00", "OtherFresh")
        val savings = data.accountRepo.create(
            data.bankAccessRepo.create("Savings Bank", "12345678", "", "savings-user").id.value,
            "DE02120300000000202051",
            accountType = "savings",
        ).id.value
        newBooking(savings, "-1.00", "SavingsFresh", day = 4)

        val vm = TransactionsViewModel(today = { today })
        vm.loadTransactions().join()
        vm.updatePeriod(Period.ALL).join()

        vm.markRead(AccountSelection.Group(GroupKey.Type("checking"))).join()
        assertEquals(mapOf(savings to 1), data.transactionRepo.countNew(), "only the group's checking accounts are cleared")
        assertTrue(vm.state.value.boldIds.containsAll(listOf(accountNew, otherNew)), "the explicit action keeps the bold rows")

        vm.markRead(AccountSelection.All).join()
        assertTrue(data.transactionRepo.countNew().isEmpty(), "All clears whatever is left")
        assertNull(vm.state.value.error)
        vm.close()
    }

    @Test
    fun `a restored account selection and a deep link clear the count like a click`() = runBlocking {
        newBooking(account, "-12.00", "Fresh")
        val vm = TransactionsViewModel(today = { today })
        vm.start().join()
        vm.selectAccounts(AccountSelection.Account(account)).join()
        assertTrue(data.transactionRepo.countNew().isEmpty(), "a click clears it")
        vm.close()

        // A later sync makes the account unread again
        data.transactionRepo.create(account, LocalDate.of(2026, 3, 5), BigDecimal("-2.00"), hash = "new-restored", isNew = true)
        val restored = TransactionsViewModel(today = { today })
        restored.start().join()
        assertEquals(AccountSelection.Account(account), restored.state.value.selection)
        assertTrue(data.transactionRepo.countNew().isEmpty(), "restoring the stored selection clears it like a click")
        restored.close()

        data.transactionRepo.create(account, LocalDate.of(2026, 3, 6), BigDecimal("-2.00"), hash = "new-deep-link", isNew = true)
        val linked = TransactionsViewModel(today = { today })
        linked.start(accountId = account).join()
        assertTrue(data.transactionRepo.countNew().isEmpty(), "start(accountId) clears it like a click")
        linked.close()
    }

    @Test
    fun `deleting the selected group falls back to all`() = runBlocking {
        val group = AccountGroupRepositoryImpl().create("Reisen")
        data.accountRepo.setGroup(account, group.id)
        val vm = TransactionsViewModel(today = { today })
        vm.start().join()
        vm.selectAccounts(AccountSelection.Group(GroupKey.Custom(group.id))).join()
        assertEquals(AccountSelection.Group(GroupKey.Custom(group.id)), vm.state.value.selection)

        vm.deleteGroup(group.id).join()
        assertEquals(AccountSelection.All, vm.state.value.selection)
        vm.close()
    }

    @Test
    fun `group actions are audited and a blank name changes nothing`() = runBlocking {
        val audit = AuditLogRepositoryImpl()
        val vm = TransactionsViewModel(today = { today })
        vm.start().join()

        vm.createGroup("Reisen").join()
        assertEquals(1, audit.findByAction("CREATE_ACCOUNT_GROUP").size)
        val group = vm.state.value.customGroups.single()

        vm.renameGroup(group.id, "Trips").join()
        assertEquals(1, audit.findByAction("RENAME_ACCOUNT_GROUP").size)
        assertEquals("Trips", vm.state.value.customGroups.single().name)

        vm.moveGroup(group.id, up = true).join()
        assertTrue(audit.findByAction("REORDER_ACCOUNT_GROUP").isNotEmpty())

        vm.moveAccountToGroup(account, group.id).join()
        assertEquals(1, audit.findByAction("MOVE_ACCOUNT_TO_GROUP").size)
        assertEquals(group.id, vm.state.value.accounts.first { it.id == account }.groupId)

        vm.createGroup("   ").join()
        assertEquals(AppStrings[StringKey.ErrorNameRequired], vm.state.value.error)
        assertEquals(1, vm.state.value.customGroups.size, "a blank name adds nothing")
        assertEquals(1, audit.findByAction("CREATE_ACCOUNT_GROUP").size, "and writes no audit entry")

        vm.deleteGroup(group.id).join()
        assertEquals(1, audit.findByAction("DELETE_ACCOUNT_GROUP").size)
        vm.close()
    }

    @Test
    fun `a filter hides rows but the remaining balances are unchanged`() = runBlocking {
        val vm = TransactionsViewModel(today = { today })
        vm.start(accountId = account).join()
        val all = vm.state.value.balances!!
        val rewe = vm.state.value.transactions.first { it.partnerName == "REWE" }

        vm.updateSearchQuery("rewe").join()

        assertEquals(1, vm.state.value.transactions.size)
        assertEquals(all[rewe.id], vm.state.value.balances!![rewe.id], "the balance after a booking never changes with a filter")
        vm.close()
    }

    @Test
    fun `exportCsv writes the balance column only when it is shown`() = runBlocking {
        val vm = TransactionsViewModel(today = { today })
        val withBalance = File(tmp, "with-balance.csv")
        vm.start(accountId = account).join()
        vm.exportCsv(withBalance).join()
        assertTrue(withBalance.readLines().first().endsWith(",Balance,Shop"), "shown columns are exported, with the shop last")

        val withoutBalance = File(tmp, "without-balance.csv")
        vm.start().join()
        vm.exportCsv(withoutBalance).join()
        assertFalse(withoutBalance.readLines().first().contains("Balance"), "hidden column stays out of the export")
        vm.close()
    }

    @Test
    fun `amount range matches absolute values in both directions`() = runBlocking {
        val vm = TransactionsViewModel(today = { today })
        vm.updatePeriod(Period.THIS_YEAR).join()
        vm.updateAmountRange(BigDecimal("25"), BigDecimal("150")).join()
        assertEquals(setOf("REWE", "UNICEF"), vm.state.value.transactions.map { it.partnerName }.toSet())
        vm.updateAmountRange(BigDecimal("1000"), null).join()
        assertEquals(listOf("Employer"), vm.state.value.transactions.map { it.partnerName }, "income matched by absolute amount")
        vm.close()
    }

    @Test
    fun `rule from a transaction escapes regex and drops reference numbers`() = runBlocking {
        val vm = TransactionsViewModel(today = { today })
        val acc = account
        data.txn(acc, LocalDate.of(2026, 3, 6), "-12.99", partner = "NETFLIX.COM 4711-2026")
        data.txn(acc, LocalDate.of(2026, 2, 6), "-12.99", partner = "NETFLIX.COM 4711-2025")
        vm.loadTransactions().join()
        val netflix = vm.state.value.transactions.first { it.partnerName!!.startsWith("NETFLIX") }

        val pattern = vm.rulePatternFor(netflix)
        assertEquals("NETFLIX\\.COM", pattern)

        vm.createRule(pattern, food).join()
        assertEquals("Rule created and applied to 2 uncategorized transactions", vm.state.value.message)
        assertEquals(2, data.transactionRepo.findItems().count { it.partnerName!!.startsWith("NETFLIX") && it.categoryId == food })
        vm.close()
    }

    @Test
    fun `rule from a paypal transaction suggests the shop`() = runBlocking {
        val vm = TransactionsViewModel(today = { today })
        data.txn(
            account,
            LocalDate.of(2026, 3, 6),
            "-12.99",
            partner = "PayPal Europe S.a.r.l. et Cie S.C.A",
            purpose = "EREF+R1 SVWZ+PP.471.PPX . Beispiel Shop GmbH, Ihr Einkauf bei Beispiel Shop GmbH",
        )
        vm.loadTransactions().join()
        val paypal = vm.state.value.transactions.first { it.partnerName!!.startsWith("PayPal") }

        assertEquals("Beispiel Shop GmbH", vm.rulePatternFor(paypal), "the shop's words replace the provider's")
        vm.close()
    }

    @Test
    fun `receipts attached from the detail panel are linked to the transaction`() = runBlocking {
        // Stored paths resolve through AppPaths.documentsDir, so the injected folder has to be that folder
        val docsDir = File(tmp, "documents")
        val previousHome = System.getProperty("findesk.home")
        try {
            System.setProperty("findesk.home", tmp.absolutePath)
            val documentService = de.findesk.document.DocumentService(ocrService = de.findesk.document.OcrService(engine = null), documentsDir = docsDir)
            val vm = TransactionsViewModel(today = { today }, documentService = documentService)
            vm.loadTransactions().join()
            val rewe = vm.state.value.transactions.first { it.partnerName == "REWE" }
            val png = File(tmp, "bon.png").also { javax.imageio.ImageIO.write(java.awt.image.BufferedImage(5, 5, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", it) }

            vm.selectTransaction(rewe).join()
            assertTrue(vm.state.value.selectedDocuments.isEmpty())
            vm.attachDocuments(rewe.id, listOf(png)).join()

            assertEquals(listOf("bon.png"), vm.state.value.selectedDocuments.map { it.fileName })
            assertEquals(1, vm.state.value.transactions.first { it.id == rewe.id }.documentCount)
            assertEquals(1, vm.state.value.selected!!.documentCount, "open panel refreshed")
            vm.close()
        } finally {
            if (previousHome == null) System.clearProperty("findesk.home") else System.setProperty("findesk.home", previousHome)
        }
    }

    @Test
    fun `auto categorize applies rules to uncategorized transactions`() = runBlocking {
        data.ruleRepo.create("kiosk", food)
        val vm = TransactionsViewModel(today = { today })
        vm.autoCategorizeTransactions().join()
        assertEquals("Categorized 1 of 2 uncategorized transactions", vm.state.value.message)
        vm.close()
    }

    @Test
    fun `accounts validate iban and cascade deletes`() = runBlocking {
        val vm = AccountsViewModel()
        vm.loadAccounts().join()
        val bankId = vm.state.value.bankAccesses.first().id

        vm.addAccount(bankId, "DE00 1234 5678 9012 3456 78", "checking", BigDecimal.ZERO).join()
        assertEquals("IBAN is not valid (checksum failed)", vm.state.value.error)

        vm.addAccount(bankId, "de44 5001 0517 5407 3249 31", "savings", BigDecimal("10")).join()
        assertEquals(2, vm.state.value.accounts.size)
        assertEquals("DE44500105175407324931", vm.state.value.accounts.last().iban)

        vm.deleteBankAccess(bankId).join()
        assertTrue(vm.state.value.accounts.isEmpty())
        assertTrue(data.transactionRepo.findItems().isEmpty())
        vm.close()
    }

    @Test
    fun `renaming one of two bank accesses at the same bank changes only that one`() = runBlocking {
        val personal = data.bankAccessRepo.create("DKB", "12030000", "BYLADEM1001", "personal").id.value
        val business = data.bankAccessRepo.create("DKB", "12030000", "BYLADEM1001", "business").id.value
        data.accountRepo.create(personal, "DE02120300000000202051")
        data.accountRepo.create(business, "DE02120300000000202052")

        val vm = AccountsViewModel()
        vm.loadAccounts().join()
        vm.updateConnection(business, "DKB Business", "12030000", "business", "").join()

        val names = vm.state.value.bankAccesses.associate { it.id to it.bankName }
        assertEquals("DKB", names[personal])
        assertEquals("DKB Business", names[business])

        val accounts = AccountRepositoryImpl().findAllItems()
        assertEquals("DKB", accounts.single { it.bankAccessId == personal }.bankName)
        assertEquals("DKB Business", accounts.single { it.bankAccessId == business }.bankName)
        assertEquals(1, AuditLogRepositoryImpl().findByAction("RENAME_BANK_ACCESS").size)
        vm.close()
    }

    @Test
    fun `a blank connection name is rejected and the stored name is unchanged`() = runBlocking {
        val bankId = data.bankAccessRepo.create("DKB", "12030000", "BYLADEM1001", "user").id.value
        val vm = AccountsViewModel()
        vm.loadAccounts().join()

        vm.updateConnection(bankId, "   ", "12030000", "user", "").join()

        assertEquals(AppStrings[StringKey.BankNameRequired], vm.state.value.error)
        assertEquals("DKB", data.bankAccessRepo.findItem(bankId)!!.bankName)
        assertTrue(AuditLogRepositoryImpl().findByAction("RENAME_BANK_ACCESS").isEmpty())
        vm.close()
    }

    @Test
    fun `a connection name is trimmed and capped at the column length`() = runBlocking {
        val bankId = data.bankAccessRepo.create("DKB", "12030000", "BYLADEM1001", "user").id.value
        val vm = AccountsViewModel()
        vm.loadAccounts().join()

        vm.updateConnection(bankId, "  DKB Business  ", "12030000", "user", "").join()
        assertEquals("DKB Business", data.bankAccessRepo.findItem(bankId)!!.bankName)

        vm.updateConnection(bankId, "x".repeat(MAX_BANK_NAME_LENGTH + 45), "12030000", "user", "").join()
        val stored = data.bankAccessRepo.findItem(bankId)!!.bankName
        assertEquals(MAX_BANK_NAME_LENGTH, stored.length)
        vm.close()
    }

    @Test
    fun `a renamed connection survives a restart`() = runBlocking {
        val bankId = data.bankAccessRepo.create("DKB", "12030000", "BYLADEM1001", "user").id.value
        val before = AccountsViewModel()
        before.loadAccounts().join()
        before.updateConnection(bankId, "DKB Business", "12030000", "user", "").join()
        before.close()

        val restarted = AccountsViewModel()
        restarted.loadAccounts().join()
        assertEquals("DKB Business", restarted.state.value.bankAccesses.single { it.id == bankId }.bankName)
        restarted.close()
    }

    @Test
    fun `collapsed bank connections persist and toggling twice expands again`() = runBlocking {
        val bank = data.bankAccessRepo.create("DKB", "12030000", "BYLADEM1001", "user").id.value
        val vm = AccountsViewModel()
        vm.loadAccounts().join()
        vm.toggleBankCollapsed(bank).join()
        assertEquals(setOf(bank), vm.state.value.collapsedBanks)
        vm.close()

        val restored = AccountsViewModel()
        restored.loadAccounts().join()
        assertEquals(setOf(bank), restored.state.value.collapsedBanks, "the collapsed bank is restored")

        restored.toggleBankCollapsed(bank).join()
        assertTrue(restored.state.value.collapsedBanks.isEmpty(), "toggling twice expands again")
        restored.close()
    }

    @Test
    fun `a collapsed bank whose bank was deleted is ignored on load`() = runBlocking {
        val gone = data.bankAccessRepo.create("Gone Bank", "12030000", "", "user").id.value
        val vm = AccountsViewModel()
        vm.loadAccounts().join()
        vm.toggleBankCollapsed(gone).join()
        vm.deleteBankAccess(gone).join()
        vm.close()

        val restored = AccountsViewModel()
        restored.loadAccounts().join()
        assertTrue(restored.state.value.collapsedBanks.isEmpty(), "a deleted bank's id is ignored")
        assertNull(restored.state.value.error)
        restored.close()
    }

    @Test
    fun `sync start date is validated and can be cleared`() = runBlocking {
        val vm = AccountsViewModel(today = { today })
        vm.loadAccounts().join()

        assertNotNull(vm.validateSyncFrom("31.02.2026"), "an impossible calendar date is rejected")
        assertNotNull(vm.validateSyncFrom("abc"), "a non-date is rejected")
        assertNotNull(vm.validateSyncFrom("21.03.2026"), "a date after today is rejected")
        assertNull(vm.validateSyncFrom("01.03.2026"), "a past date is accepted")

        val bankId = vm.state.value.bankAccesses.first().id
        data.bankAccessRepo.setSyncFrom(bankId, today.minusDays(30))
        assertNotNull(data.bankAccessRepo.findItem(bankId)!!.syncFrom)

        vm.clearSyncFrom(bankId).join()
        assertNull(data.bankAccessRepo.findItem(bankId)!!.syncFrom)
        assertTrue(AuditLogRepositoryImpl().findByAction("SET_SYNC_FROM").isNotEmpty())
        vm.close()
    }

    @Test
    fun `renameAccount stores the name and audits only a change`() = runBlocking {
        val vm = AccountsViewModel()
        vm.loadAccounts().join()
        val audit = AuditLogRepositoryImpl()

        vm.renameAccount(account, "Haushalt").join()
        assertEquals("Haushalt", data.accountRepo.findAllItems().first { it.id == account }.name)
        assertEquals(1, audit.findByAction("RENAME_ACCOUNT").size, "one entry for the first name")

        vm.renameAccount(account, "Haushalt").join()
        assertEquals(1, audit.findByAction("RENAME_ACCOUNT").size, "renaming to the same name writes nothing")

        vm.renameAccount(account, "   ").join()
        assertNull(data.accountRepo.findAllItems().first { it.id == account }.name, "blank resets to null")
        assertEquals(2, audit.findByAction("RENAME_ACCOUNT").size, "clearing writes one entry")

        vm.openDetail(account).join()
        vm.renameAccount(account, "Reisekasse").join()
        assertEquals("Reisekasse", vm.state.value.detail?.account?.name, "an open detail view shows the new name")
        vm.close()
    }

    @Test
    fun `setAccountType stores and audits a valid type and refuses an unknown one`() = runBlocking {
        val vm = AccountsViewModel()
        vm.loadAccounts().join()
        val audit = AuditLogRepositoryImpl()

        vm.setAccountType(account, "loan").join()
        assertEquals("loan", data.accountRepo.findAllItems().first { it.id == account }.accountType)
        val entry = audit.findByAction("CHANGE_ACCOUNT_TYPE").single()
        assertTrue(entry.details!!.contains("Account $account: checking -> loan"), entry.details)

        vm.setAccountType(account, "zebra").join()
        assertEquals("loan", data.accountRepo.findAllItems().first { it.id == account }.accountType, "an unknown type changes nothing")
        assertEquals(1, audit.findByAction("CHANGE_ACCOUNT_TYPE").size, "and writes no audit entry")
        assertEquals(AppStrings[StringKey.ErrorAccountTypeInvalid], vm.state.value.error)
        vm.close()
    }

    @Test
    fun `account name and label fall back to the localized type`() {
        val s = Translations.of(AppLanguage.EN)
        val plain = data.accountRepo.findAllItems().first { it.id == account }
        assertEquals("Checking …${plain.iban.takeLast(4)}", s.accountName(plain), "no name -> the localized type and the IBAN's last 4")
        assertEquals("Test Bank ${Formats.iban(plain.iban)}", accountLabel(plain))

        data.accountRepo.rename(account, "Haushalt")
        val named = data.accountRepo.findAllItems().first { it.id == account }
        assertEquals("Haushalt", s.accountName(named))
        assertEquals("Test Bank · Haushalt ${Formats.iban(named.iban)}", accountLabel(named))
    }

    @Test
    fun `reports view model loads and exports`() = runBlocking {
        val vm = ReportsViewModel()
        vm.loadTaxReport(2026).join()
        assertEquals(BigDecimal("2500.00"), vm.state.value.taxReport?.totalIncome)

        val pdf = File(tmp, "r.pdf")
        vm.exportToPdf(pdf).join()
        assertTrue(pdf.length() > 0)
        assertEquals("Saved r.pdf", vm.state.value.message)
        vm.close()
    }

    @Test
    fun `settings validates rules and deleting a category unassigns transactions`() = runBlocking {
        val vm = SettingsViewModel(dataDirectory = tmp.absolutePath)
        vm.load().join()
        assertNotNull(vm.validateRule("(unclosed"))
        assertNull(vm.validateRule("rewe|edeka"))
        assertEquals("Category already exists", vm.validateCategory("food", "#000000"))

        vm.setDarkTheme(true).join()
        assertTrue(SettingsViewModel(dataDirectory = tmp.absolutePath).also { it.load().join() }.state.value.darkTheme)

        vm.deleteCategory(food).join()
        assertNull(data.transactionRepo.findItems().first { it.partnerName == "REWE" }.categoryId)
        vm.close()
    }

    @Test
    fun `protocol trace setting persists and saves the captured trace`() = runBlocking {
        de.findesk.banking.ProtocolTraceStore.clear()
        val vm = SettingsViewModel(dataDirectory = tmp.absolutePath)
        vm.load().join()
        try {
            vm.setProtocolTraceEnabled(true).join()
            assertTrue(vm.state.value.protocolTraceEnabled)
            assertTrue(de.findesk.banking.ProtocolTraceStore.enabled)
            assertTrue(SettingsViewModel(dataDirectory = tmp.absolutePath).also { it.load().join() }.state.value.protocolTraceEnabled)

            val out = File(tmp, "trace.txt")
            vm.saveProtocolTrace(out).join()
            assertFalse(out.exists())
            assertNotNull(vm.state.value.error)

            de.findesk.banking.ProtocolTraceStore.publish(
                de.findesk.banking.ProtocolTrace(
                    java.time.LocalDateTime.of(2026, 1, 1, 0, 0),
                    "Test Bank",
                    "12345678",
                    "300",
                    listOf(de.findesk.banking.TraceLine(1, "userId=1111111111")),
                ),
            )
            vm.saveProtocolTrace(out).join()
            assertTrue(out.readText().contains("bank: Test Bank"))
        } finally {
            de.findesk.banking.ProtocolTraceStore.clear()
            de.findesk.banking.ProtocolTraceStore.enabled = false
            vm.close()
        }
    }

    @Test
    fun `updateConnection rejects a bank code that is not 8 digits`() = runBlocking {
        val bankId = data.bankAccessRepo.create("DKB", "12030000", "BYLADEM1001", "user").id.value
        val vm = AccountsViewModel()
        vm.loadAccounts().join()

        vm.updateConnection(bankId, "DKB", "1203000", "user", "").join()

        assertEquals(AppStrings[StringKey.BlzMustBe8Digits], vm.state.value.error)
        assertEquals("12030000", data.bankAccessRepo.findItem(bankId)!!.blz)
        vm.close()
    }

    @Test
    fun `updateConnection refuses while the bank is syncing`() = runBlocking {
        val bankId = data.bankAccessRepo.create("DKB", "12030000", "BYLADEM1001", "user").id.value
        data.bankAccessRepo.updateConnection(bankId, serverUrl = "https://fints.example/pintan")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gateway = object : FinTSGateway {
            override fun fetchAll(connection: FinTSConnection, interaction: BankingInteraction, since: (String) -> LocalDate?, to: LocalDate): List<AccountSnapshot> {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                return emptyList()
            }

            override fun transfer(connection: FinTSConnection, interaction: BankingInteraction, fromIban: String, order: TransferOrder): FinTSClient.TransferResult = throw UnsupportedOperationException()

            override fun instantTransfer(connection: FinTSConnection, interaction: BankingInteraction, fromIban: String, order: TransferOrder): FinTSClient.TransferResult = throw UnsupportedOperationException()
        }
        val service = BankingService(finTSClient = FinTSClient(gateway = gateway, passportDir = File(tmp, "sync-passports")), today = { today })
        val vm = AccountsViewModel(bankingService = service)
        vm.loadAccounts().join()

        val sync = vm.syncBankAccess(bankId)
        assertTrue(entered.await(5, TimeUnit.SECONDS), "the sync reached the gateway")
        assertEquals(bankId, vm.state.value.syncingBankId)

        vm.updateConnection(bankId, "DKB", "12030000", "user", "").join()

        assertEquals(AppStrings[StringKey.ErrorConnectionBusy], vm.state.value.error)

        release.countDown()
        sync.join()
        vm.close()
    }
}
