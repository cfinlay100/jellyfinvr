package dev.jellyfinvr

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import kotlin.math.abs
import kotlin.math.max

/**
 * Directional focus for a floating panel driven by a controller stick, independent of Android's
 * own focus so pointer clicks keep working on the first press. The highlight is a ring drawn as
 * the focused view's foreground. Views count as targets while they are visible, clickable and not
 * covered by an opaque sibling drawn on top (such as a details sheet over the grid). A view tagged
 * with a string keeps its place when its screen is rebuilt: the replacement with the same tag is
 * focused instead. Call on the main thread.
 */
internal class PanelFocus(
    private val root: ViewGroup,
    /**
     * Where focus goes, best first, when nothing is focused yet or the focused view has gone. An
     * empty list while the screen is still loading makes a shown highlight wait for it.
     */
    private val preferred: () -> List<View> = { emptyList() },
) {
  private val context: Context get() = root.context
  private var current: View? = null
  private var key: Any? = null
  private var covered: Drawable? = null
  private var shown = false
  private val ring: Drawable by lazy {
    GradientDrawable().apply {
      val density = context.resources.displayMetrics.density
      setColor(Color.argb(28, 255, 255, 255))
      setStroke((3 * density + .5f).toInt(), Color.WHITE)
      cornerRadius = 12 * density
    }
  }

  /** The highlighted view, or null when the highlight is hidden. */
  val focused: View? get() = current.takeIf { shown }

  private class Target(val view: View, val rect: Rect, val scrollers: List<Pair<View, Rect>>)

  /**
   * Moves or activates focus for a D-pad key code. The first key after the highlight was hidden
   * only shows it. Returns false when the key was not used, including while a text field takes
   * typing: up and down leave the field, other keys stay with it.
   */
  fun navigate(keyCode: Int): Boolean {
    val direction = when (keyCode) {
      KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
      KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> keyCode
      KeyEvent.KEYCODE_DPAD_CENTER -> 0
      else -> return false
    }
    val typing = root.findFocus() as? EditText
    if (typing != null) {
      if (direction != KeyEvent.KEYCODE_DPAD_UP && direction != KeyEvent.KEYCODE_DPAD_DOWN) return false
      stopTyping(typing)
      if (current !== typing) { current = typing; key = typing.tag }
      shown = true
    }
    val targets = targets()
    val now = targets.firstOrNull { it.view === current }
    if (now == null || !shown) {
      (now ?: replacement(targets) ?: targets.firstOrNull { it.view.isEnabled })?.let(::show)
      return true
    }
    if (direction == 0) {
      activate(now.view)
      return true
    }
    val next = pick(now, targets.filter { it.view.isEnabled && it.view !== now.view }, direction)
    if (next != null) show(next)
    return true
  }

  /** Hides the highlight, keeping its place for the next key; used when the pointer takes over. */
  fun hide() {
    restore()
    shown = false
  }

  /** Shows the highlight on the preferred view as soon as the screen offers one. */
  fun reveal() {
    restore()
    current = null
    key = null
    shown = true
    follow()
  }

  // Rebuilt screens drop the focused view; keep the highlight on its replacement.
  private val layout = android.view.ViewTreeObserver.OnGlobalLayoutListener { follow() }

  init {
    root.viewTreeObserver.addOnGlobalLayoutListener(layout)
  }

  /** Stops following layouts; call while the root is still attached, before discarding it. */
  fun dispose() {
    hide()
    current = null
    root.viewTreeObserver.removeOnGlobalLayoutListener(layout)
  }

  private fun follow() {
    if (!shown) return
    val list = targets()
    if (list.any { it.view === current }) return
    replacement(list)?.let(::show)
  }

  /** The rebuilt twin of the focused view, or else the screen's preferred start. */
  private fun replacement(list: List<Target>): Target? =
      key?.let { k -> list.firstOrNull { it.view.tag == k } }
          ?: preferred().firstNotNullOfOrNull { p -> list.firstOrNull { it.view === p } }

  private fun activate(view: View) {
    if (!view.isEnabled) return
    if (view is EditText) {
      view.requestFocus()
      (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
          ?.showSoftInput(view, 0)
      return
    }
    view.performClick()
  }

  private fun stopTyping(field: EditText) {
    (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
        ?.hideSoftInputFromWindow(field.windowToken, 0)
    field.clearFocus()
  }

  private fun show(target: Target) {
    val view = target.view
    if (view !== current || !shown) {
      restore()
      current = view
      key = view.tag
      covered = view.foreground
      view.foreground = ring
      shown = true
    }
    // Show some of the neighbours too, without pushing a tall card out of a short scrolling area.
    val margin = (32 * context.resources.displayMetrics.density).toInt()
    val x = target.scrollers.minOfOrNull { (it.second.width() - view.width) / 2 }?.coerceIn(0, margin) ?: margin
    val y = target.scrollers.minOfOrNull { (it.second.height() - view.height) / 2 }?.coerceIn(0, margin) ?: margin
    view.requestRectangleOnScreen(Rect(-x, -y, view.width + x, view.height + y), true)
  }

  private fun restore() {
    current?.let { if (it.foreground === ring) it.foreground = covered }
    covered = null
  }

  /** Every shown, clickable view with its bounds in root coordinates and its scrolling ancestors. */
  private fun targets(): List<Target> {
    val found = mutableListOf<Target>()
    fun visit(view: View, left: Int, top: Int, scrollers: List<Pair<View, Rect>>) {
      if (view.visibility != View.VISIBLE || view.width <= 0 || view.height <= 0) return
      val rect = Rect(left, top, left + view.width, top + view.height)
      if (view !== root && (view.isClickable || view is EditText)) found += Target(view, rect, scrollers)
      if (view !is ViewGroup) return
      val inner = if (view is ScrollView || view is HorizontalScrollView) scrollers + (view to rect) else scrollers
      var first = 0
      if (view is FrameLayout) {
        for (i in view.childCount - 1 downTo 0) {
          val child = view.getChildAt(i)
          if (child.visibility == View.VISIBLE && child.background != null && child.left <= 0 && child.top <= 0 &&
              child.right >= view.width && child.bottom >= view.height) { first = i; break }
        }
      }
      for (i in first until view.childCount) {
        val child = view.getChildAt(i)
        visit(child, left + child.left - view.scrollX, top + child.top - view.scrollY, inner)
      }
    }
    visit(root, 0, 0, emptyList())
    return found
  }

  /**
   * Picks the nearest target in a direction, in the manner of Android's FocusFinder. Targets hidden
   * in a scrolling area are reachable only from inside that area, so a stick press never jumps to a
   * card scrolled out of sight in another row. Up and down stay within the same part of the panel
   * (a side menu or the content beside it). Down from a card enters its own buttons; up from them
   * returns to the card.
   */
  private fun pick(from: Target, all: List<Target>, direction: Int): Target? {
    val source = from.rect
    val home = from.scrollers.map { it.first }.toSet()
    val vertical = direction == KeyEvent.KEYCODE_DPAD_UP || direction == KeyEvent.KEYCODE_DPAD_DOWN
    val area = region(from.view)
    val reachable = all.filter { target ->
      target.scrollers.all { (scroller, viewport) -> scroller in home || Rect.intersects(viewport, target.rect) } &&
          (!vertical || region(target.view) === area)
    }
    when (direction) {
      KeyEvent.KEYCODE_DPAD_DOWN -> reachable.filter { isInside(it.view, from.view) }
          .minWithOrNull(compareBy<Target> { it.rect.top }.thenBy { it.rect.left })?.let { return it }
      KeyEvent.KEYCODE_DPAD_UP -> reachable.filter { isInside(from.view, it.view) }
          .maxByOrNull { depth(it.view) }?.let { return it }
    }
    var best: Target? = null
    for (target in reachable) {
      if (isInside(target.view, from.view) || isInside(from.view, target.view)) continue
      if (!isCandidate(source, target.rect, direction)) continue
      if (best == null || better(direction, source, target.rect, best.rect)) best = target
    }
    return best
  }

  /** The child of the root that holds [view]. */
  private fun region(view: View): View? {
    var child = view
    while (true) {
      val parent = child.parent
      if (parent === root) return child
      child = parent as? View ?: return null
    }
  }

  private fun isInside(view: View, ancestor: View): Boolean {
    var parent = view.parent
    while (parent is View) {
      if (parent === ancestor) return true
      parent = parent.parent
    }
    return false
  }

  private fun depth(view: View): Int {
    var count = 0
    var parent = view.parent
    while (parent is View) { count++; parent = parent.parent }
    return count
  }

  private fun isCandidate(src: Rect, dest: Rect, direction: Int) = when (direction) {
    KeyEvent.KEYCODE_DPAD_LEFT -> (src.right > dest.right || src.left >= dest.right) && src.left > dest.left
    KeyEvent.KEYCODE_DPAD_RIGHT -> (src.left < dest.left || src.right <= dest.left) && src.right < dest.right
    KeyEvent.KEYCODE_DPAD_UP -> (src.bottom > dest.bottom || src.top >= dest.bottom) && src.top > dest.top
    else -> (src.top < dest.top || src.bottom <= dest.top) && src.bottom < dest.bottom
  }

  private fun inBeam(direction: Int, src: Rect, dest: Rect) = when (direction) {
    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> dest.bottom > src.top && dest.top < src.bottom
    else -> dest.right > src.left && dest.left < src.right
  }

  private fun major(direction: Int, src: Rect, dest: Rect) = max(0, when (direction) {
    KeyEvent.KEYCODE_DPAD_LEFT -> src.left - dest.right
    KeyEvent.KEYCODE_DPAD_RIGHT -> dest.left - src.right
    KeyEvent.KEYCODE_DPAD_UP -> src.top - dest.bottom
    else -> dest.top - src.bottom
  })

  private fun majorToFarEdge(direction: Int, src: Rect, dest: Rect) = max(1, when (direction) {
    KeyEvent.KEYCODE_DPAD_LEFT -> src.left - dest.left
    KeyEvent.KEYCODE_DPAD_RIGHT -> dest.right - src.right
    KeyEvent.KEYCODE_DPAD_UP -> src.top - dest.top
    else -> dest.bottom - src.bottom
  })

  private fun minor(direction: Int, src: Rect, dest: Rect) = when (direction) {
    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> abs(src.centerY() - dest.centerY())
    else -> abs(src.centerX() - dest.centerX())
  }

  /**
   * True when [a] is a better move than [b]: a target in line wins, then a weighted distance. A
   * near tie keeps [b], the earlier view in reading order.
   */
  private fun better(direction: Int, src: Rect, a: Rect, b: Rect): Boolean {
    val aBeam = inBeam(direction, src, a)
    val bBeam = inBeam(direction, src, b)
    if (aBeam != bBeam) {
      val inLine = if (aBeam) a else b
      val other = if (aBeam) b else a
      val horizontal = direction == KeyEvent.KEYCODE_DPAD_LEFT || direction == KeyEvent.KEYCODE_DPAD_RIGHT
      val beamWins = horizontal || major(direction, src, inLine) < majorToFarEdge(direction, src, other)
      if (beamWins) return aBeam
    }
    val tie = 4 * context.resources.displayMetrics.density
    if (major(direction, src, a) == major(direction, src, b) &&
        abs(minor(direction, src, a) - minor(direction, src, b)) <= tie) return false
    fun score(r: Rect): Long {
      val m = major(direction, src, r).toLong()
      val n = minor(direction, src, r).toLong()
      return 13 * m * m + n * n
    }
    return score(a) < score(b)
  }
}
