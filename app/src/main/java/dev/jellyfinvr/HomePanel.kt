package dev.jellyfinvr

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.UUID
import java.util.concurrent.Executors

internal class HomePanel(
    private val context: Context,
    private val play: (Account, Title, Boolean) -> Unit,
    private val lab: () -> Unit,
    private val demo: () -> Unit,
    private val store: AccountStore = AccountStore(context.noBackupFilesDir)
) {
    val view: FrameLayout = object : FrameLayout(context) {
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) focus.hide()
            return super.dispatchTouchEvent(event)
        }
    }
    /** Controller highlight for the sign-in screen; the library keeps its own. */
    private val focus = PanelFocus(view) { listOfNotNull(start) }
    private var start: View? = null
    private var accountsBack: (() -> Unit)? = null
    private val deviceId = context.getSharedPreferences("installation", Context.MODE_PRIVATE).let { settings ->
        settings.getString("id", null) ?: UUID.randomUUID().toString().also {
            settings.edit().putString("id", it).apply()
        }
    }
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var profiles = emptyList<Account>()
    private var library: LibraryPanel? = null
    private var generation = 0
    private var closed = false
    private val mint = DeckStyle.CYAN
    private val white = DeckStyle.TEXT
    private val muted = DeckStyle.MUTED
    private val ink = DeckStyle.INK
    private fun dp(n: Int) = (n * context.resources.displayMetrics.density).toInt()

    init {
        view.setBackgroundColor(ink)
        view.addView(label("Opening Finema…", 26))
        val initial = generation
        worker.execute {
            val result = runCatching { store.read() }
            main.post {
                if (generation != initial) return@post
                profiles = result.getOrDefault(emptyList())
                val account = profiles.firstOrNull()
                if (account != null) browse(account)
                else accounts(if (result.isFailure) "Saved sessions unavailable. Please sign in again." else "")
            }
        }
    }

    private fun label(title: String, size: Int = 19, color: Int = white) = TextView(context).apply {
        text = title
        textSize = size.toFloat()
        setTextColor(color)
        setPadding(0, dp(5), 0, dp(5))
    }

    private fun box(color: Int) = GradientDrawable().apply {
        cornerRadius = dp(14).toFloat()
        setColor(color)
    }

    private fun action(name: String, primary: Boolean = false, onClick: () -> Unit) = Button(context).apply {
        text = name
        isAllCaps = false
        textSize = 19f
        minHeight = dp(56)
        setTextColor(if (primary) ink else white)
        background = box(DeckStyle.TEXT)
        backgroundTintList = if (primary) DeckStyle.accentTint() else theatreTint(DeckStyle.SURFACE)
        typeface = DeckStyle.MEDIUM
        stateListAnimator = null
        setPadding(dp(20), dp(10), dp(20), dp(10))
        setOnClickListener { onClick() }
    }

    private fun LinearLayout.line(child: View) {
        addView(child, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    }

    private fun input(hintText: String, type: Int) = EditText(context).apply {
        hint = hintText
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or type
        setHintTextColor(muted)
        setTextColor(white)
        textSize = 20f
        background = box(ink)
        setPadding(dp(18), dp(14), dp(18), dp(14))
        isSaveEnabled = false
    }

    private fun accounts(message: String = "", address: String = "") {
        if (closed) return
        val stick = library?.focusedView != null
        library?.close()
        library = null
        if (stick) focus.reveal()
        view.removeAllViews()
        generation++
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(50), dp(32), dp(50), dp(32))
        }
        val left = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, dp(52), 0)
        }
        val form = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = box(DeckStyle.PANEL)
            setPadding(dp(30), dp(22), dp(30), dp(22))
        }
        view.addView(row)
        for (column in listOf(left, form)) {
            row.addView(ScrollView(context).apply { addView(column) }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        val server = input("https://your-server.example", InputType.TYPE_TEXT_VARIATION_URI)
        server.setText(address)
        val username = input("Username", InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
        val password = input("Password", InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val feedback = label(message, 18, mint)
        val connect = action("Quick Connect", true) {}
        val login = action("Sign in") {}
        val cancel = action("Cancel") { accounts() }
        cancel.visibility = View.GONE
        accountsBack = {
            when {
                cancel.visibility == View.VISIBLE -> cancel.performClick()
                view.findFocus() is EditText -> {
                    val field = view.findFocus()
                    (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                        ?.hideSoftInputFromWindow(field.windowToken, 0)
                    field.clearFocus()
                }
                profiles.isNotEmpty() -> browse(profiles.first())
            }
        }

        fun busy(active: Boolean) {
            listOf(server, username, password, connect, login).forEach { it.isEnabled = !active }
            cancel.visibility = if (active) View.VISIBLE else View.GONE
        }

        fun signIn(quick: Boolean) {
            val client = try {
                JellyfinClient(server.text.toString(), deviceId)
            } catch (e: IllegalArgumentException) {
                feedback.text = e.message
                return
            }
            val name = username.text.toString().trim()
            val secret = if (quick) "" else password.text.toString()
            password.text.clear()
            busy(true)
            feedback.text = "Contacting Jellyfin…"
            val attempt = ++generation
            fun runStep(link: LinkCode?, remaining: Int) {
                if (attempt != generation) return
                worker.execute {
                    val result = runCatching {
                        when {
                            !quick -> client.login(name, secret)
                            link == null -> client.beginQuickConnect()
                            else -> client.pollQuickConnect(link)
                        }
                    }
                    main.post {
                        if (attempt != generation) return@post
                        val next = result.getOrNull()
                        when {
                            next is Account -> select(next)
                            result.isFailure -> {
                                busy(false)
                                val error = result.exceptionOrNull()
                                feedback.text = if (error is java.io.IOException || error is IllegalArgumentException)
                                    error.message else "Could not sign in. Check the address and try again."
                            }
                            remaining <= 0 -> {
                                busy(false)
                                feedback.text = "Code expired. Request a new code."
                            }
                            else -> {
                                val code = next as? LinkCode ?: requireNotNull(link)
                                feedback.text = "Enter ${code.code} in Quick Connect on a signed-in Jellyfin device."
                                main.postDelayed({ runStep(code, remaining - 1) }, 3000)
                            }
                        }
                    }
                }
            }
            runStep(null, 60)
        }

        connect.setOnClickListener { signIn(true) }
        login.setOnClickListener { signIn(false) }
        left.line(label("Finema", 46).apply { setTypeface(typeface, Typeface.BOLD) })
        left.line(label("Watch in your room, settle into Cinema or take a seat in Orbit.", 22, muted))
        val clip = action("Play 30-second test clip", true) { accounts(); demo() }
        start = clip
        left.line(clip)
        val labButton = action("Open playback lab") { accounts(); lab() }.apply { visibility = View.GONE }
        val advanced = action("Developer options") {}
        advanced.setOnClickListener {
            val expand = labButton.visibility != View.VISIBLE
            labButton.visibility = if (expand) View.VISIBLE else View.GONE
            advanced.text = if (expand) "Hide developer options" else "Developer options"
        }
        left.line(advanced)
        left.line(labButton)
        left.line(action("Open-source licences") { licences() })
        if (profiles.isNotEmpty()) left.line(label("Saved profiles", 23))
        profiles.forEach { account ->
            val profile = LinearLayout(context)
            val open = action("${account.name}  ·  ${android.net.Uri.parse(account.server).host}") {
                select(account)
            }
            if (start === clip) start = open
            profile.addView(open, LinearLayout.LayoutParams(0, -2, 1f))
            profile.addView(action("Sign out") { remove(account) })
            left.line(profile)
        }
        form.line(label("Connect to Jellyfin", 28))
        form.line(server)
        form.line(connect)
        form.line(label("Or use your account", 17, muted))
        form.line(username)
        form.line(password)
        form.line(login)
        form.line(feedback)
        form.line(cancel)
    }

    /** Shows the bundled open-source notices; Back returns to the accounts screen. */
    private fun licences() {
        if (closed) return
        view.removeAllViews()
        generation++
        val page = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(50), dp(28), dp(50), dp(28))
        }
        val back = action("Back") { accounts() }
        val heading = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        heading.addView(back)
        heading.addView(label("Open-source licences", 30).apply { setPadding(dp(24), 0, 0, 0) })
        page.line(heading)
        val text = runCatching { context.assets.open("licenses.txt").bufferedReader().use { it.readText() } }
            .getOrDefault("Licence notices are unavailable in this build.")
        val body = label(text, 16, white).apply { setTextIsSelectable(false) }
        val scroll = ScrollView(context).apply {
            background = box(DeckStyle.PANEL)
            setPadding(dp(28), dp(18), dp(28), dp(18))
            addView(body)
        }
        page.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        view.addView(page, FrameLayout.LayoutParams(-1, -1))
        start = back
        accountsBack = { accounts() }
    }

    private fun select(account: Account) {
        if (closed) return
        profiles = listOf(account) + profiles.filterNot { it.server == account.server && it.userId == account.userId }
        val snapshot = profiles
        worker.execute {
            val saved = runCatching { store.write(snapshot) }
            if (saved.isFailure) main.post {
                if (!closed) android.widget.Toast.makeText(context, "Session available for this launch only", android.widget.Toast.LENGTH_LONG).show()
            }
        }
        browse(account)
    }

    private fun remove(account: Account) {
        profiles = profiles - account
        val snapshot = profiles
        accounts("Signing out…")
        val attempt = generation
        worker.execute {
            val saved = runCatching { store.write(snapshot) }
            val revoked = runCatching { JellyfinClient(account.server, account.deviceId).logout(account) }
            main.post {
                if (generation == attempt) accounts(when {
                    saved.isFailure -> "Could not erase session. Clear app storage."
                    revoked.isFailure -> "Removed locally. Revoke this device on your server."
                    else -> "Signed out."
                })
            }
        }
    }

    private fun browse(account: Account) {
        generation++
        val stick = focus.focused != null || library?.focusedView != null
        focus.hide()
        start = null
        accountsBack = null
        library?.close()
        view.removeAllViews()
        // Music in the library gives way to a video or the playback lab.
        val panel = LibraryPanel(context, account, { title, resume -> pauseMusic(); play(account, title, resume) },
            { accounts() }, {
                profiles = profiles - account
                val remaining = profiles
                worker.execute { runCatching { store.write(remaining) } }
                accounts("Session expired. Sign in again.", account.server)
            })
        library = panel
        view.addView(panel.view)
        if (stick) panel.revealFocus()
    }

    fun goBack() {
        if (!closed) library?.goBack() ?: accountsBack?.invoke()
    }

    fun refresh() = library?.refresh()

    /**
     * Pauses the library's music, if any is playing; the viewer resumes it from the music bar.
     * Call on the main thread, such as when the app loses focus. Leaving the library (sign-out,
     * switching profile or [close]) stops the music altogether.
     */
    fun pauseMusic() {
        library?.pauseMusic()
    }

    /**
     * Moves or activates the controller highlight on the visible screen for a D-pad key code
     * (up, down, left, right or centre). Returns false when the key was not used, such as left or
     * right while a text field takes typing. Call on the main thread.
     */
    fun navigate(keyCode: Int): Boolean {
        if (closed) return false
        return library?.navigate(keyCode) ?: focus.navigate(keyCode)
    }

    fun close() {
        closed = true
        generation++
        main.removeCallbacksAndMessages(null)
        library?.close()
        focus.dispose()
        worker.shutdown()
    }
}
