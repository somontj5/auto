import com.macropilotai.autoclicker.engine.*
import com.macropilotai.autoclicker.engine.Target
import org.junit.Assert.*
import org.junit.Test

private class FakePhone : Device {
    var time = 0L
    var coins = 100L
    var ai = false
    val visibleAt = HashMap<String, Long>()
    val taps = ArrayList<Int>()
    val typed = ArrayList<String>()
    var onTap: (Int) -> Unit = {}
    override fun now() = time
    var onSleep: () -> Unit = {}
    override fun sleep(ms: Long) {
        time += ms
        onSleep()
    }
    override val stopped = false
    override fun refresh() {}
    override fun locate(target: Target): Found? =
        if ((visibleAt[target.text] ?: Long.MAX_VALUE) <= time) Found() else null
    override fun gesture(strokes: List<Stroke>, screen: IntArray?, shift: Found) {
        val x = strokes[0].points[0][0]
        taps.add(x)
        onTap(x)
    }
    var fieldOpensAt = 0L
    override fun typeText(text: String): Boolean {
        if (time < fieldOpensAt) return false
        typed.add(text)
        return true
    }
    override fun key(name: String) {}
    override fun launch(pkg: String) {}
    override fun readText(region: IntArray, screen: IntArray?) = "%,d".format(java.util.Locale.US, coins)
    override val aiAvailable get() = ai
    val tasks = ArrayList<AiTask>()
    var answer: (AiTask) -> AiAction = { AiAction("tap", 9, 9, reason = "закрыть окно") }
    override fun askAi(task: AiTask): AiAction {
        tasks.add(task)
        return answer(task)
    }
    override fun landmark(x: Int, y: Int) = Target("text", text = "cross")
    override fun screenSize() = intArrayOf(720, 1440)
    override fun review(problem: String): Review = Review.Fail("человек: $problem")
    override fun status(text: String) {}
    override fun errorShot() = ""
    var sameUntil = 0L
    override fun looksLike(stepId: String) = time < sameUntil
}

private fun text(t: String) = Target("text", text = t)
private fun tap(x: Int, t: String, retap: Boolean = false, until: Boolean = false) =
    Step(name = t, target = text(t), strokes = listOf(Stroke.tap(x, 0)), retap = retap, untilNext = until)
/** A window that is cheap to look for, like the recorded optional windows. */
private fun quick(t: String) = Target("image", image = t, text = t, anywhere = false)
private val region = intArrayOf(0, 0, 10, 10)
private val before = Step(type = "coinsBefore", region = region)
private val after = Step(type = "coinsAfter", region = region)

class EngineTest {
    private val phone = FakePhone()
    private fun run(s: Scenario, learned: (Scenario) -> Unit = {}) =
        Runner(phone, s, learned).runAccount(Account("bob", "pw"))

    @Test fun waitsForLateButtonAndCountsCoins() {
        phone.visibleAt["collect"] = 45_000
        phone.onTap = { phone.coins += 50 }
        val r = run(Scenario(steps = listOf(before, tap(1, "collect"), after)))
        assertEquals("success", r.status)
        assertEquals(100L, r.coinsBefore)
        assertEquals(150L, r.coinsAfter)
        assertTrue(phone.time >= 45_000)
    }

    @Test fun unchangedCoinsIsFailure() {
        phone.visibleAt["collect"] = 0
        assertEquals("failed", run(Scenario(steps = listOf(before, tap(1, "collect"), after))).status)
    }

    @Test fun timeoutFailsWithReason() {
        val r = run(Scenario(steps = listOf(tap(1, "never")), timeoutSec = 5))
        assertEquals("failed", r.status)
        assertTrue(r.reason.contains("never"))
    }

    @Test fun popupIsClosedBeforeTheButtonAndCanFail() {
        phone.visibleAt["play"] = 0
        phone.visibleAt["ad"] = 0
        phone.onTap = { if (it == 7) phone.visibleAt.remove("ad") }
        val ad = Branch(name = "ad", target = quick("ad"), steps = listOf(tap(7, "ad").copy(target = quick("ad"))))
        run(Scenario(steps = listOf(tap(1, "play")), popups = listOf(ad)))
        assertEquals(listOf(7, 1), phone.taps)
        phone.visibleAt["bad"] = 0
        val bad = Branch(name = "bad", target = quick("bad"), then = "fail", message = "Неверный пароль")
        val r = run(Scenario(steps = listOf(tap(1, "play")), popups = listOf(bad)))
        assertEquals("Неверный пароль", r.reason)
    }

    @Test fun aiSolutionIsSavedAfterItWorks() {
        phone.ai = true
        phone.onTap = { if (it == 9) phone.visibleAt["play"] = phone.time }
        var saved: Scenario? = null
        run(Scenario(steps = listOf(tap(1, "play")), timeoutSec = 3)) { saved = it }
        assertEquals("ai", saved!!.steps[0].branches.single().source)
    }

    @Test fun lostTapIsRepeated() {
        phone.visibleAt["a"] = 0
        phone.onTap = { if (it == 1 && phone.taps.size == 2) phone.visibleAt["b"] = phone.time }
        run(Scenario(steps = listOf(tap(1, "a", retap = true), tap(2, "b"))))
        assertEquals(listOf(1, 1, 2), phone.taps)
    }

    @Test fun tapsUntilNextAppearsEvenAcrossAPause() {
        phone.visibleAt["a"] = 0
        phone.onTap = { if (phone.taps.size == 3) phone.visibleAt["b"] = phone.time }
        run(Scenario(steps = listOf(tap(1, "a", until = true), Step(type = "wait", delayMs = 500), tap(2, "b"))))
        assertEquals(listOf(1, 1, 1, 2), phone.taps)
    }

    @Test fun lostCollectTapIsRepeatedWhenCoinsStay() {
        phone.visibleAt["collect"] = 0
        phone.onTap = { if (phone.taps.size == 2) phone.coins += 5 }
        val r = run(Scenario(steps = listOf(before, tap(1, "collect", retap = true), after)))
        assertEquals("success", r.status)
        assertEquals(listOf(1, 1), phone.taps)
    }

    @Test fun variablesAndResetSteps() {
        phone.visibleAt["exit"] = 0
        run(Scenario(steps = listOf(Step(type = "text", value = "{login}:{password}")),
            resetSteps = listOf(tap(5, "missing"), tap(6, "exit"))))
        assertEquals(listOf("bob:pw"), phone.typed)
        assertEquals(listOf(6), phone.taps)
    }

    @Test fun matcherFindsShiftedPatchAndRejectsDimmed() {
        val rnd = java.util.Random(1)
        val img = Gray(200, 120, IntArray(200 * 120) { rnd.nextInt(256) })
        val t = img.crop(120, 60, 24, 24)
        val m = Matcher.find(img, t, 10, 10, 0.85, true)!!
        assertEquals(120, m.x)
        assertEquals(60, m.y)
        val dim = Gray(img.w, img.h, IntArray(img.px.size) { img.px[it] / 3 })
        assertNull(Matcher.find(dim, t, 120, 60, 0.85, true))
    }

    @Test fun matcherFindsButtonSizedPictureAtAnyOffset() {
        // Blocks and gradients, like game graphics.
        val rnd = java.util.Random(2)
        val cells = IntArray(40 * 80) { rnd.nextInt(256) }
        val img = Gray(360, 720, IntArray(360 * 720) { (cells[(it / 360 / 9) * 40 + it % 360 / 9] + it % 7 * 3) % 256 })
        for ((x, y) in listOf(201 to 403, 87 to 610, 250 to 30)) {
            val m = Matcher.find(img, img.crop(x, y, 64, 64), 0, 0, 0.85, true)!!
            assertEquals(x, m.x)
            assertEquals(y, m.y)
        }
        val absent = Gray(64, 64, IntArray(64 * 64) { rnd.nextInt(256) })
        assertNull(Matcher.find(img, absent, 0, 0, 0.85, true))
    }

    @Test fun fieldWithOldLoginIsTappedByPlaceUntilItOpens() {
        phone.fieldOpensAt = 9_000
        val r = run(Scenario(steps = listOf(tap(3, "old login"), Step(type = "text", value = "{login}"))))
        assertEquals("unchecked", r.status)
        assertEquals(listOf("bob"), phone.typed)
        assertTrue(phone.taps.size > 1 && phone.taps.all { it == 3 })
    }

    @Test fun bypassAddedDuringTheRunIsUsedAndSaved() {
        phone.visibleAt["offer"] = 0
        phone.onTap = { if (it == 7) { phone.visibleAt.remove("offer"); phone.visibleAt["play"] = phone.time } }
        var saved: Scenario? = null
        val runner = Runner(phone, Scenario(steps = listOf(tap(1, "play")))) { saved = it }
        runner.addPopup(Branch(name = "offer", target = text("offer"), steps = listOf(tap(7, "offer"))))
        runner.runAccount(Account("bob", "pw"))
        assertEquals(listOf(7, 1), phone.taps)
        assertEquals("offer", saved!!.popups.single().name)
    }

    private val walk = Step(name = "walk", target = text("joystick"), soft = true, delayMs = 40_000,
        strokes = listOf(Stroke.tap(8, 0)))

    @Test fun walkWaitsForTheEndOfLoading() {
        phone.visibleAt["joystick"] = 55_000
        var at = 0L
        phone.onTap = { at = phone.time }
        run(Scenario(steps = listOf(walk)))
        assertTrue(at in 55_000..57_000)
    }

    @Test fun walkStillRunsWhenItsPictureNeverMatches() {
        var at = 0L
        phone.onTap = { at = phone.time }
        val r = run(Scenario(steps = listOf(walk)))
        assertEquals("unchecked", r.status)
        assertEquals(listOf(8), phone.taps)
        assertTrue(at >= 70_000)
    }

    @Test fun forkTakesOnePathAndGoesOn() {
        val fork = Step(type = "if", target = text("offer"), yes = listOf(tap(2, "offer")), no = listOf(tap(3, "play")))
        val s = Scenario(steps = listOf(fork, tap(4, "play")))
        phone.visibleAt["play"] = 0
        run(s)
        assertEquals(listOf(3, 4), phone.taps)
        phone.taps.clear()
        phone.visibleAt["offer"] = 0
        run(s)
        assertEquals(listOf(2, 4), phone.taps)
        assertEquals(s.toJson().toString(), Scenario.from(s.toJson()).toJson().toString())
    }

    @Test fun waitsForLoadingToEndAndThenPauses() {
        phone.visibleAt["loading"] = 2_000
        phone.visibleAt["play"] = 0
        var at = 0L
        phone.onTap = { at = phone.time }
        phone.onSleep = { if (phone.time >= 30_000) phone.visibleAt.remove("loading") }
        run(Scenario(steps = listOf(Step(type = "waitGone", target = text("loading"), afterMs = 4000), tap(1, "play"))))
        assertTrue(at >= 34_000)
    }

    @Test fun windowAppearingTogetherWithTheButtonIsClosedFirst() {
        phone.visibleAt["play"] = 3_000
        phone.visibleAt["ad"] = 3_000
        phone.onTap = { if (it == 7) phone.visibleAt.remove("ad") }
        val ad = Branch(name = "ad", target = quick("ad"), steps = listOf(tap(7, "ad").copy(target = quick("ad"))))
        run(Scenario(steps = listOf(tap(1, "play")), popups = listOf(ad)))
        assertEquals(listOf(7, 1), phone.taps)
    }

    @Test fun rewindGoesOneStepBackOrToTheStart() {
        for ((to, expected) in listOf("previous" to listOf(1, 2, 2, 3), "start" to listOf(1, 2, 1, 2, 3))) {
            phone.taps.clear()
            for (name in listOf("a", "b", "c")) phone.visibleAt[name] = 0
            phone.visibleAt.remove("c")
            val runner = Runner(phone, Scenario(steps = listOf(tap(1, "a"), tap(2, "b"), tap(3, "c")))) {}
            var asked = false
            phone.onTap = {
                if (it == 2 && !asked) {
                    asked = true
                    runner.rewind(to)
                } else if (it == 2) phone.visibleAt["c"] = phone.time
            }
            runner.runAccount(Account("bob", "pw"))
            assertEquals(expected, phone.taps)
        }
    }

    @Test fun coinsAndJson() {
        assertEquals(59_075_840L, parseCoins("59,075,840"))
        assertNull(parseCoins("59M"))
        val s = Scenario(steps = listOf(tap(3, "x").copy(screen = intArrayOf(1, 2))), useAi = false)
        assertEquals(s.toJson().toString(), Scenario.from(s.toJson()).toJson().toString())
    }

    @Test fun tapStaysOnScreenWhenSavedOrientationDiffers() {
        val rect = intArrayOf(1000, 600, 60, 60)
        val moved = place(listOf(Stroke.tap(1030, 630)), intArrayOf(720, 1600), intArrayOf(1600, 720),
            Found(-400, -500, rect))
        assertArrayEquals(intArrayOf(630, 130, 0), moved[0].points[0])
    }

    @Test fun windowThatDoesNotCloseDoesNotFailTheAccount() {
        phone.visibleAt["ad"] = 0
        phone.visibleAt["play"] = 0
        val ad = Branch(name = "ad", target = quick("ad"), steps = listOf(tap(7, "ad").copy(target = quick("ad"))))
        val r = run(Scenario(steps = listOf(tap(1, "play"), tap(2, "play")), popups = listOf(ad), timeoutSec = 5))
        assertEquals("unchecked", r.status)
        assertEquals(3, phone.taps.count { it == 7 })
        assertEquals(listOf(1, 2), phone.taps.filter { it != 7 })
    }

    @Test fun bypassWithMissingSecondButtonIsDropped() {
        phone.visibleAt["ad"] = 0
        phone.visibleAt["play"] = 0
        phone.onTap = { if (it == 7) phone.visibleAt.remove("ad") }
        val ad = Branch(name = "ad", target = quick("ad"), steps = listOf(tap(7, "ad").copy(target = quick("ad")), tap(8, "never")))
        val r = run(Scenario(steps = listOf(tap(1, "play")), popups = listOf(ad)))
        assertEquals("unchecked", r.status)
        assertEquals(listOf(7, 1), phone.taps)
    }

    @Test fun optionalWindowsStayInTheirPlaceAndColorSurvivesJson() {
        val t = Target("image", image = "x.png")
        val s = Scenario(popups = listOf(Branch(name = "Необязательное окно 1", target = t),
            Branch(name = "реклама", target = t))).windowsInPlace()
        assertEquals(listOf(false, true), s.popups.map { it.target!!.anywhere })
        val c = Target("color", rect = intArrayOf(5, 6, 1, 1), color = 0x20C040, threshold = 0.88)
        assertTrue(c.visual)
        assertEquals(0x20C040, Target.from(c.toJson())!!.color)
        assertTrue(colorClose(0x20C040, 0x30B050, 0.88))
        assertFalse(colorClose(0x20C040, 0xC02040, 0.88))
    }

    @Test fun aiActsSeveralTimesAndSeesTheWholePlan() {
        phone.ai = true
        phone.onTap = { if (it == 9 && phone.taps.size == 3) phone.visibleAt["play"] = phone.time }
        val r = run(Scenario(steps = listOf(tap(1, "play")), goal = "собрать монеты", aiAfterSec = 2))
        assertEquals("unchecked", r.status)
        assertEquals(listOf(9, 9, 9, 1), phone.taps)
        assertEquals("собрать монеты", phone.tasks[0].goal)
        assertTrue(phone.tasks[0].plan.contains("1. play"))
        assertEquals(2, phone.tasks[2].tried.size)
    }

    @Test fun aiCanJumpToAnotherStep() {
        phone.ai = true
        phone.visibleAt["a"] = 0
        phone.visibleAt["c"] = 0
        phone.answer = { AiAction("goto", step = 3) }
        run(Scenario(steps = listOf(tap(1, "a"), tap(2, "b"), tap(3, "c")), aiAfterSec = 2))
        assertEquals(listOf(1, 3), phone.taps)
    }

    @Test fun buttonAtItsPlaceIsTappedWithoutDelay() {
        phone.visibleAt["play"] = 0
        var at = -1L
        phone.onTap = { at = phone.time }
        val far = Branch(name = "far", target = text("far"), steps = listOf(tap(7, "far")))
        run(Scenario(steps = listOf(tap(1, "play")), popups = listOf(far)))
        assertEquals(0L, at)
    }

    @Test fun endlessLoadingGoesToTheNextStepAfterTheLimit() {
        phone.visibleAt["loading"] = 0
        phone.visibleAt["play"] = 0
        var at = 0L
        phone.onTap = { at = phone.time }
        val r = run(Scenario(steps = listOf(Step(type = "waitGone", target = text("loading"), timeoutSec = 20), tap(1, "play"))))
        assertEquals("unchecked", r.status)
        assertTrue(at in 20_000..23_000)
    }

    @Test fun loadingIsKnownByTheWholeScreenWhenThePictureDoesNotMatch() {
        phone.sameUntil = 30_000
        phone.visibleAt["play"] = 30_000
        var at = 0L
        phone.onTap = { at = phone.time }
        run(Scenario(steps = listOf(Step(type = "waitGone", target = text("loading")), tap(1, "play"))))
        assertTrue(at in 30_000..33_000)
    }

    @Test fun collectedMarkLastsTwelveHours() {
        assertTrue(stillCollected(1000, 1000 + COLLECTED_MS - 1))
        assertFalse(stillCollected(1000, 1000 + COLLECTED_MS))
        val a = IntArray(100) { 50 }
        assertTrue(sameScreen(a, IntArray(100) { if (it < 15) 200 else 55 }))
        assertFalse(sameScreen(a, IntArray(100) { if (it < 40) 200 else 50 }))
    }

    @Test fun visibleNextButtonOutweighsASimilarScreen() {
        phone.sameUntil = 1_000_000
        phone.visibleAt["play"] = 0
        var at = 0L
        phone.onTap = { at = phone.time }
        run(Scenario(steps = listOf(Step(type = "waitGone", target = text("loading")), tap(1, "play"))))
        assertTrue(at < 15_000)
    }

    @Test
    fun navigationButtonsAreRecognised() {
        assertEquals("recents", navKeyName("com.android.systemui:id/recent_apps", ""))
        assertEquals("home", navKeyName("com.android.systemui:id/home", "Home"))
        assertEquals("back", navKeyName("", "Назад"))
        assertNull(navKeyName("com.android.systemui:id/clock", "12:00"))
    }
}
