package com.openrs.dash.diagnostics

import com.openrs.dash.data.ForscanCatalogData

/** How far a research run goes: a quick pass over every module, or the deep sweep of one module. */
enum class ResearchDepth { QUICK, DEEP }

/**
 * One module address a research run asks (#708). [confirmed] is false where the address comes from another Ford
 * platform's table and has not been seen answering on a Focus RS: the screen and the export label say so, and nothing
 * the app shows elsewhere may rest on it (owner: no guessed car facts).
 */
data class ResearchTarget(
    val module: String,
    val name: String,
    val requestId: Int,
    /** The app has never had an answer from this address: one identification read decides whether it is asked more. */
    val firstContact: Boolean,
    val confirmed: Boolean,
    val dids: List<Int>,
) {
    val responseId: Int get() = requestId + 8
    /** The module's name in the export's probe files: an unconfirmed address says so there too. */
    val exportLabel: String get() = if (confirmed) module else "${module}_unconfirmed"
}

/**
 * What a research run asks. Every request is one Mode 22 read (`22 DH DL`), the request the pollers and the DID prober
 * already send; the run sends nothing else. The bundled catalog names many readings but holds an address (DID) for few
 * of them, so the quick pass is an identification read per module plus the DIDs the catalog does hold, and finding a
 * reading nobody has an address for takes the deep sweep of a module's ranges.
 */
object ResearchPlan {

    /**
     * ISO 14229-1's vehicleManufacturerECUSoftwareNumber: a part number, the same on every car with that software, so
     * it names the module without identifying the car. Any reply to it, a refusal included, shows a module is there.
     */
    const val IDENT_DID = 0xF188

    private class Address(val module: String, val name: String, val requestId: Int, val firstContact: Boolean,
                          val confirmed: Boolean = true, val catalogId: String? = module)

    /** Another Ford platform's address, never seen answering on a Focus RS. */
    const val UNCONFIRMED = "address from another Ford platform, unconfirmed here"

    // Confirmed rows are CLAUDE.md's ECU table (modules this app polls or scans). 0x784 answered one read on one car
    // (#229). The unconfirmed rows are diagnostic addresses published for other Ford platforms (PAM 0x736 and FDIM 0x7A6
    // in a Falcon address table, RCM 0x737 in a Mustang one): whether a Focus RS has a module there is what the run asks.
    private val ADDRESSES = listOf(
        Address("PCM", "Powertrain Control Module", 0x7E0, firstContact = false),
        Address("BCM", "Body Control Module", 0x726, firstContact = false),
        Address("AWD", "All-Wheel Drive Module", 0x703, firstContact = false),
        Address("PSCM", "Power Steering Control Module", 0x730, firstContact = false),
        Address("ABS", "Anti-Lock Brake System", 0x760, firstContact = false),
        Address("FENG", "Module at 0x727", 0x727, firstContact = false, catalogId = null),
        Address("RSProt", "Module at 0x731", 0x731, firstContact = false, catalogId = null),
        Address("GFM", "Generic Function Module", 0x7D2, firstContact = false, catalogId = null),
        Address("IPC", "Instrument Panel Cluster", 0x720, firstContact = true),
        Address("HVAC", "Climate Control Module", 0x733, firstContact = true),
        Address("ICM", "Instrument Cluster Module", 0x784, firstContact = true),
        Address("PAM", "Parking Aid Module", 0x736, firstContact = true, confirmed = false),
        Address("RCM", "Restraints Control Module", 0x737, firstContact = true, confirmed = false),
        Address("FDIM", "Front Display Interface Module", 0x7A6, firstContact = true, confirmed = false, catalogId = null),
    )

    /** The quick pass: every address, its identification read first, then the DIDs the catalog holds for it. */
    fun quick(catalog: ForscanCatalogData?): List<ResearchTarget> = ADDRESSES.map { a ->
        val known = catalog?.modules?.firstOrNull { it.id == a.catalogId }?.pids.orEmpty()
            .mapNotNull { it.did.removePrefix("0x").toIntOrNull(16) }.filter { it != IDENT_DID }
        ResearchTarget(a.module, a.name, a.requestId, a.firstContact, a.confirmed, listOf(IDENT_DID) + known.distinct().sorted())
    }

    /** The deep sweep of one module: its identification read, then every DID of its ranges. Null for an unknown module. */
    fun deep(module: String): ResearchTarget? = ADDRESSES.firstOrNull { it.module == module }?.let { a ->
        ResearchTarget(a.module, a.name, a.requestId, a.firstContact, a.confirmed,
            listOf(IDENT_DID) + sweepRanges(a.module).flatMap { it.toList() }.distinct().filter { it != IDENT_DID })
    }

    val modules: List<String> get() = ADDRESSES.map { it.module }

    /**
     * The DID ranges swept per module: the ranges the DID prober has always offered (where this app's polled DIDs for
     * that module sit), and three general ones for a module with none of its own. A choice of where to look, not a
     * statement of what a module holds.
     */
    fun sweepRanges(module: String): List<IntRange> = when (module) {
        "PCM", "OBDII" -> listOf(0x0100..0x0FFF, 0xF400..0xF4FF)
        "BCM" -> listOf(0x2800..0x28FF, 0x4000..0x40FF, 0xDD00..0xDDFF)
        "AWD" -> listOf(0x1E00..0x1EFF, 0xEE00..0xEEFF)
        "PSCM" -> listOf(0xFD00..0xFDFF)
        else -> listOf(0x0100..0x01FF, 0xEE00..0xEEFF, 0xFD00..0xFDFF)
    }
}
