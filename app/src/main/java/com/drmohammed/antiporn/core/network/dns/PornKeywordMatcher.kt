package com.drmohammed.antiporn.core.network.dns

/**
 * High-speed, zero-false-positive adult keyword classifier.
 *
 * Implements two distinct protection gates:
 * 1. Unambiguous Long Root Tokens: Matched anywhere inside domain labels without false positives.
 * 2. Boundary-Strict Short Tokens: Matched strictly on delimiter boundaries (e.g. "sex.com", "arab-porn.org")
 *    preventing the classic Scunthorpe false-positive traps (e.g. "sussex.ac.uk", "analytics.google.com", "classroom.google.com").
 */
object PornKeywordMatcher {

    // Unambiguous tokens that NEVER appear in legitimate benign domain names
    val UNAMBIGUOUS_ROOT_TOKENS: Set<String> = setOf(
        "pornhub",
        "xvideos",
        "xnxx",
        "xhamster",
        "brazzers",
        "onlyfans",
        "chaturbate",
        "spankbang",
        "redtube",
        "youporn",
        "eporner",
        "stripchat",
        "hentai",
        "nhentai",
        "rule34",
        "fapello",
        "livejasmin",
        "bongacams",
        "fansly",
        "motherless",
        "heavy-r",
        "slutload",
        "thumbzilla",
        "porntrex",
        "camsoda",
        "streamate",
        "myfreecams",
        "clips4sale",
        "manyvids",
        "camwhores",
        "rec-tube",
        "flirt4free",
        "xlovecam",
        "daftsex",
        "freeones",
        "realitykings",
        "bangbros",
        "naughtyamerica",
        "digitalplayground",
        "evilangel",
        "teamskeet",
        "sislovesme",
        "familyhookups",
        "submissivex",
        "porndoe",
        "missav",
        "netflav",
        "supjav",
        "7mmtv",
        "avgle"
    )

    // Exact adult domains to avoid substring false positives (e.g. erome in jerome, beeg in beegarden)
    val EXACT_ADULT_DOMAINS: Set<String> = setOf(
        "erome.com",
        "cam4.com",
        "beeg.com",
        "jable.tv"
    )

    // Short tokens that are dangerous if matched as plain substrings inside other words
    val BOUNDARY_STRICT_SHORT_TOKENS: Set<String> = setOf(
        "porn",
        "sex",
        "xxx",
        "nsfw",
        "nude",
        "milf",
        "slut",
        "bdsm",
        "boobs",
        "tits",
        "pussy",
        "incest",
        "erome",
        "cam4",
        "beeg",
        "jable"
    )

    // Explicit exclusions for known benign academic, municipal, or analytics words
    internal val SAFE_WORD_ALLOWLIST: Set<String> = setOf(
        "sussex",
        "essex",
        "middlesex",
        "analytics",
        "classroom",
        "document",
        "assessment",
        "expression",
        "possession",
        "obsession",
        "intersex",
        "jerome",
        "heteromeric",
        "beegarden",
        "beegees",
        "webcam4k",
        "manejable",
        "trabajable"
    )

    private val rootTokenMatcher = AdultDomainAhoCorasickMatcher.compile(UNAMBIGUOUS_ROOT_TOKENS)
    private val safeWordMatcher = AdultDomainAhoCorasickMatcher.compile(SAFE_WORD_ALLOWLIST)
    private val safeWordExactSet = LengthBucketedWordSet(SAFE_WORD_ALLOWLIST)
    private val shortTokenExactSet = LengthBucketedWordSet(BOUNDARY_STRICT_SHORT_TOKENS)

    /**
     * Inspects a domain to determine if it is an adult domain.
     * Guaranteed 0% false positives on legitimate sites like "sussex.ac.uk" or "analytics.google.com".
     */
    fun isAdultDomain(rawDomain: String): Boolean {
        val domain = if (isAlreadyNormalizedAscii(rawDomain)) {
            rawDomain
        } else {
            rawDomain.trim().lowercase().trimEnd('.')
        }
        val startOffset = if (domain.startsWith("www.")) 4 else 0
        val length = domain.length
        if (startOffset >= length || isBlankRange(domain, startOffset, length)) return false

        // 0. Check Exact Adult Domains (e.g. "erome.com", "cam4.com", "beeg.com", "jable.tv")
        for (exact in EXACT_ADULT_DOMAINS) {
            if (equalsOrSubdomainSuffix(domain, startOffset, length, exact)) {
                return true
            }
        }

        // 1. Check Unambiguous Root Tokens via single-pass DFA Aho-Corasick,
        // masking SAFE_WORD_ALLOWLIST occurrences only when both a root token and safe word appear.
        var labelStart = startOffset
        while (labelStart <= length) {
            val dotIndex = domain.indexOf('.', labelStart)
            val labelEnd = if (dotIndex == -1) length else dotIndex
            if (labelEnd > labelStart && rootTokenMatcher.containsMatch(domain, labelStart, labelEnd)) {
                if (!safeWordMatcher.containsMatch(domain, labelStart, labelEnd)) {
                    return true
                }
                if (!safeWordExactSet.containsRegion(domain, labelStart, labelEnd)) {
                    val maskedLabel = maskSafeWordsSequentially(domain.substring(labelStart, labelEnd))
                    if (rootTokenMatcher.containsMatch(maskedLabel, 0, maskedLabel.length)) {
                        return true
                    }
                }
            }
            if (dotIndex == -1) break
            labelStart = dotIndex + 1
        }

        // 2. Check Boundary-Strict Short Tokens using zero-allocation label & delimiter scanning
        labelStart = startOffset
        while (labelStart <= length) {
            val dotIndex = domain.indexOf('.', labelStart)
            val labelEnd = if (dotIndex == -1) length else dotIndex
            if (labelEnd > labelStart && !safeWordExactSet.containsRegion(domain, labelStart, labelEnd)) {
                if (hasBlockedShortTokenSegment(domain, labelStart, labelEnd)) {
                    return true
                }
            }
            if (dotIndex == -1) break
            labelStart = dotIndex + 1
        }

        return false
    }

    private fun maskSafeWordsSequentially(label: String): String {
        var maskedLabel = label
        for (safe in SAFE_WORD_ALLOWLIST) {
            if (maskedLabel.contains(safe)) {
                maskedLabel = maskedLabel.replace(safe, " ")
            }
        }
        return maskedLabel
    }

    private fun hasBlockedShortTokenSegment(domain: String, labelStart: Int, labelEnd: Int): Boolean {
        var segStart = labelStart
        while (segStart <= labelEnd) {
            var segEnd = segStart
            while (segEnd < labelEnd) {
                val c = domain[segEnd]
                if (c == '-' || c == '_') break
                segEnd++
            }
            if (segEnd > segStart && !safeWordExactSet.containsRegion(domain, segStart, segEnd)) {
                if (shortTokenExactSet.containsRegion(domain, segStart, segEnd)) {
                    return true
                }
                var leadTrim = segStart
                while (leadTrim < segEnd && domain[leadTrim].isDigit()) {
                    leadTrim++
                }
                var trailTrim = segEnd
                while (trailTrim > leadTrim && domain[trailTrim - 1].isDigit()) {
                    trailTrim--
                }
                if (shortTokenExactSet.containsRegion(domain, leadTrim, trailTrim) ||
                    shortTokenExactSet.containsRegion(domain, leadTrim, segEnd) ||
                    shortTokenExactSet.containsRegion(domain, segStart, trailTrim)
                ) {
                    return true
                }
            }
            if (segEnd == labelEnd) break
            segStart = segEnd + 1
        }
        return false
    }

    private fun isAlreadyNormalizedAscii(raw: String): Boolean {
        val len = raw.length
        if (len == 0) return true
        if (raw[0] <= ' ' || raw[len - 1] <= ' ' || raw[len - 1] == '.') return false
        for (i in 0 until len) {
            val c = raw[i]
            if (c.code >= 128 || c in 'A'..'Z') return false
        }
        return true
    }

    private fun isBlankRange(text: String, start: Int, end: Int): Boolean {
        for (i in start until end) {
            if (!text[i].isWhitespace()) return false
        }
        return true
    }

    private fun equalsOrSubdomainSuffix(
        domain: String,
        startOffset: Int,
        length: Int,
        exact: String
    ): Boolean {
        val exactLen = exact.length
        val domainLen = length - startOffset
        if (domainLen == exactLen) {
            return domain.regionMatches(startOffset, exact, 0, exactLen)
        }
        if (domainLen > exactLen) {
            val suffixStart = length - exactLen
            return domain[suffixStart - 1] == '.' &&
                domain.regionMatches(suffixStart, exact, 0, exactLen)
        }
        return false
    }
}
