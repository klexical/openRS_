package com.openrs.dash.ui

import com.openrs.dash.ui.units.tyreLimit
import com.openrs.dash.ui.units.tyreReading
import com.openrs.dash.ui.units.tyreToPsi
import java.util.Locale
import kotlin.math.round

/**
 * Settings store a Float. Widening 33.95f to Double gives 33.9500007629…, so an exact
 * 33.95 psi reply would wrongly trigger LOW. Recover the BCM step only when it saves
 * as the identical Float. A limit between steps keeps its exact, unrounded value.
 */
internal fun Float.asTyreLimit(): Double {
    val step = round(toDouble() * 20.0) / 20.0
    return if (step.toFloat() == this) step else toDouble()
}

/**
 * One TPMS threshold in the Settings editor (#219). The physical value is stored in PSI ([psi]); the field shows it
 * in the staged Tire Pressure unit. Until the field is edited the exact stored PSI is kept — switching units, an
 * unchanged SAVE, CANCEL or RESET never feed a rounded display string back into the saved threshold. An edited field
 * is converted to PSI exactly once, on SAVE (or when the unit changes).
 */
data class TyreThreshold(val psi: Float, val text: String, val edited: Boolean = false) {

    /** Never reformat an edit in progress. Nearby limits can require extra precision for untouched fields. */
    internal fun editorText(staged: UserPrefs): String =
        if (edited) text else staged.tyreReading(psi.asTyreLimit(), Locale.ROOT)

    /** The user typed [newText] (in [unit]). */
    fun edit(newText: String) = copy(text = newText, edited = true)

    /** The staged unit changed from [from] to [to]: re-show the same physical value in the new unit. */
    fun convert(from: String, to: String): TyreThreshold {
        val p = resolvePsi(from) ?: return copy(text = text)          // unparseable edit stays as typed
        return TyreThreshold(p, display(p, to), edited = false)
    }

    /** Canonical PSI for SAVE: the stored value if untouched, else the parsed field. Null = not a number. */
    fun resolvePsi(unit: String): Float? {
        if (!edited) return psi
        val v = text.trim().replace(',', '.').toFloatOrNull() ?: return null
        return tyreToPsi(v.toDouble(), unit).toFloat().takeIf { it.isFinite() }
    }

    companion object {
        fun of(psi: Float, unit: String) = TyreThreshold(psi, display(psi, unit))

        /** An individual limit for presets and conversion. The editable number stays locale-independent. */
        fun display(psi: Float, unit: String): String = tyreLimit(psi.asTyreLimit(), unit, Locale.ROOT)
    }
}
