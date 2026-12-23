package mascot.overlay

/**
 * v3.9.95 (sub 3446): 他アプリのライブ通知（昇格通知）が出ている間、
 * マスコットの常駐通知の昇格要求だけを外してステータスバーのチップを
 * 譲るための判定。codex/live-chip-yield (a57186e) の設計を現行版へ
 * 載せ替えたもの。通知の本文・タイトルは扱わない（診断用に発信元
 * パッケージ・カテゴリ・template・extra の有無だけを持つ）。
 *
 * Android 16 以降、昇格通知が2つ以上あるとチップがどちらも
 * アイコンだけに縮み、Google マップの「あと何駅」等の文字が
 * 見えなくなる（2026-12-14 実機報告）。譲るのは昇格だけで、
 * 常駐通知そのもの（本文・ボタン）は通知欄に残す。
 *
 * v4.0.11 (sub 4017): 2026-12-18 に再発（マスコットと位置ピンの
 * チップが2つ並んだ）。相手が昇格通知でなくても、システムの
 * 継続中アクティビティチップ（ナビ等）として出る形があり、
 * 昇格印だけでは拾えない。ナビ分類の継続中通知と
 * ProgressStyle の継続中通知も予備判定に加える。
 *
 * v4.0.16 (sub 4045): 予備判定の誤検知で譲り続けた（主判定0・
 * 予備判定1のまま昇格しない実機診断）。旧予備判定は「昇格要求
 * extra か短文 extra のどちらか」だったが、短文だけでは絶対に
 * 昇格しないので確実な誤検知。短文は昇格の必須条件でもない
 * （短文なしでチップが出る通知もある）ため、短文条件は落とし、
 * 予備判定は ongoing＋昇格要求あり＋
 * hasPromotableCharacteristics() とする。要求と条件を満たして
 * いてもシステムが昇格させていない通知があり得るため、予備判定
 * だけの譲りには期限を付け、主判定が立たないまま期限を過ぎたら
 * 譲りを解除する（ナビ・進捗は対象外）。
 */
internal object LiveChipLogic {
    /** 昇格要求の extra キー（API 36.1 追加のため文字列で参照する）。 */
    const val REQUEST_PROMOTION_EXTRA = "android.requestPromotedOngoing"

    /** チップの短文 extra キー（setShortCriticalText の保存先）。 */
    const val SHORT_CRITICAL_TEXT_EXTRA = "android.shortCriticalText"

    /** Notification.CATEGORY_NAVIGATION と同じ文字列。 */
    const val CATEGORY_NAVIGATION = "navigation"

    /** ProgressStyle の template extra 値。 */
    const val TEMPLATE_PROGRESS_STYLE =
        "android.app.Notification\$ProgressStyle"

    /** 他アプリのライブ通知が消えてからチップを戻すまでの待ち。 */
    const val RESTORE_DELAY_MS = 2_000L

    /**
     * 予備判定だけの譲りの期限。主判定（昇格印）が立たないまま
     * この時間を過ぎたら、昇格していない通知とみなして譲りを
     * 解除する。再走査・更新で期限は延びない。
     */
    const val FALLBACK_YIELD_TTL_MS = 45_000L

    enum class Match { PRIMARY, FALLBACK, NAVIGATION, PROGRESS }

    /**
     * 他アプリのライブ通知かどうか。
     * 主判定: システムが付けた昇格印（FLAG_PROMOTED_ONGOING）。
     * 予備判定: ongoing で昇格要求があり、昇格条件
     * （hasPromotableCharacteristics）を満たす、またはナビ分類、
     * または ProgressStyle。短文 extra は条件にしない（短文だけ
     * では昇格せず、短文なしでもチップは出る）。ナビは昇格通知で
     * なくてもシステムの継続中チップとして出るため、昇格印が
     * 無くても譲る（sub 4017）。音楽等の通常の継続中通知
     * （MediaStyle・分類なし）では譲らない。
     */
    fun match(
        sdk: Int,
        isOwnPackage: Boolean,
        promoted: Boolean,
        ongoing: Boolean,
        requested: Boolean,
        promotable: Boolean = false,
        category: String? = null,
        template: String? = null,
        isGroupSummary: Boolean = false
    ): Match? = when {
        isOwnPackage -> null
        sdk < 36 -> null
        // グループ要約だけではチップは出ない。子通知側で拾う。
        isGroupSummary -> null
        promoted -> Match.PRIMARY
        ongoing && requested && promotable -> Match.FALLBACK
        ongoing && category == CATEGORY_NAVIGATION -> Match.NAVIGATION
        ongoing && template == TEMPLATE_PROGRESS_STYLE -> Match.PROGRESS
        else -> null
    }

    /**
     * 診断用の内訳。本文・タイトル・短文の中身は含めない。
     * extra は有無だけを持つ。
     */
    data class Detail(
        val sourcePackage: String?,
        val category: String?,
        val template: String?,
        val promoted: Boolean,
        val ongoing: Boolean,
        val requested: Boolean,
        val hasShortCriticalText: Boolean,
        val promotable: Boolean
    ) {
        /** 「pkg・カテゴリx・template y・extra[要求あり…]」の形。 */
        fun diagnosticText(): String {
            val templateShort = template
                ?.substringAfterLast('.')
                ?.substringAfterLast('$')
                ?.takeIf { it.isNotBlank() } ?: "なし"
            fun yn(b: Boolean) = if (b) "あり" else "なし"
            return "${sourcePackage ?: "発信元不明"}" +
                "・カテゴリ ${category ?: "なし"}" +
                "・template $templateShort" +
                "・extra[昇格印${yn(promoted)}／継続中${yn(ongoing)}／" +
                "昇格要求${yn(requested)}／短文${yn(hasShortCriticalText)}／" +
                "昇格条件${yn(promotable)}]"
        }
    }

    /**
     * 通知リスナーの許可が「今のコンポーネント」に付いているか。
     * v4.0.9 でソースのパッケージ名を変えたため、有効リストに
     * 旧クラス名の文字列が残っていても今のリスナーは接続しない。
     * パッケージ名の部分一致で許可済みと誤判定しないよう、
     * `package/class` の完全一致で見る（sub 4017）。
     * enabled_notification_listeners は `:` 区切りで、クラス名が
     * `.` 始まりの短縮形のこともある。
     */
    fun isListenerComponentEnabled(
        enabledListeners: String?,
        packageName: String,
        className: String
    ): Boolean {
        if (enabledListeners.isNullOrBlank()) return false
        return enabledListeners.split(':').any { entry ->
            val trimmed = entry.trim()
            val slash = trimmed.indexOf('/')
            if (slash <= 0) return@any false
            if (trimmed.substring(0, slash) != packageName) return@any false
            val cls = trimmed.substring(slash + 1)
            cls == className ||
                (cls.startsWith(".") && packageName + cls == className)
        }
    }

    data class Counts(
        val primary: Int = 0,
        /** 期限内の予備判定（譲り対象）。 */
        val fallback: Int = 0,
        val navigation: Int = 0,
        val progress: Int = 0,
        /** 期限切れの予備判定（譲らない。診断用）。 */
        val fallbackExpired: Int = 0
    ) {
        val total: Int get() = primary + fallback + navigation + progress
        val active: Boolean get() = total > 0
    }

    /**
     * 通知キーごとの判定を保持し、「譲り対象の有無」の変化だけを
     * 返す。予備判定は最初に見た時刻から [FALLBACK_YIELD_TTL_MS]
     * で期限切れになり、譲り対象から外れる（主判定・ナビ・進捗は
     * 期限なし）。再走査・更新では予備判定の開始時刻を延ばさない。
     * 件数はサービス側スレッドからも読むため、読み書きを同期化する。
     */
    class Tracker {
        private data class Tracked(
            val match: Match,
            val detail: Detail?,
            val firstSeenMs: Long
        )

        private val matches = mutableMapOf<String, Tracked>()

        private fun isYielding(t: Tracked, nowMs: Long): Boolean =
            t.match != Match.FALLBACK ||
                nowMs - t.firstSeenMs < FALLBACK_YIELD_TTL_MS

        @Synchronized
        fun countsAt(nowMs: Long): Counts = Counts(
            primary = matches.values.count { it.match == Match.PRIMARY },
            fallback = matches.values.count {
                it.match == Match.FALLBACK && isYielding(it, nowMs)
            },
            navigation = matches.values.count {
                it.match == Match.NAVIGATION
            },
            progress = matches.values.count {
                it.match == Match.PROGRESS
            },
            fallbackExpired = matches.values.count {
                it.match == Match.FALLBACK && !isYielding(it, nowMs)
            }
        )

        val counts: Counts
            get() = countsAt(System.currentTimeMillis())

        /** 譲り対象＋期限切れ予備の内訳（診断用、本文は含めない）。 */
        val details: List<Detail>
            @Synchronized get() = matches.values
                .mapNotNull { it.detail }
                .distinctBy { it.sourcePackage to it.template }
                .sortedBy { it.sourcePackage }

        /** 投稿・更新・削除（match=null）で1件を付け替える。 */
        @Synchronized
        fun update(
            key: String,
            match: Match?,
            sourcePackage: String? = null,
            detail: Detail? = null,
            nowMs: Long = System.currentTimeMillis()
        ): Boolean {
            val wasActive = countsAt(nowMs).active
            if (match == null) {
                matches.remove(key)
            } else {
                val prev = matches[key]
                // 同じ通知の更新では予備判定の期限を延ばさない。
                val firstSeen = if (prev != null &&
                    prev.match == match
                ) {
                    prev.firstSeenMs
                } else {
                    nowMs
                }
                matches[key] = Tracked(
                    match,
                    detail ?: sourcePackage?.let {
                        Detail(it, null, null, false, true,
                            false, false, false)
                    },
                    firstSeen
                )
            }
            return wasActive != countsAt(nowMs).active
        }

        /** 再接続時の走査で作り直す。取得失敗（null）では前の値を保つ。 */
        @Synchronized
        fun replace(
            scan: Map<String, Match>?,
            nowMs: Long = System.currentTimeMillis()
        ): Boolean = replaceWithDetails(
            scan?.mapValues { it.value to null }, nowMs
        )

        /** 内訳付きの走査で作り直す。再走査で予備の期限は延びない。 */
        @Synchronized
        fun replaceWithDetails(
            scan: Map<String, Pair<Match, Detail?>>?,
            nowMs: Long = System.currentTimeMillis()
        ): Boolean {
            if (scan == null) return false
            val wasActive = countsAt(nowMs).active
            val prev = HashMap(matches)
            matches.clear()
            scan.forEach { (key, value) ->
                val old = prev[key]
                val firstSeen = if (old != null &&
                    old.match == value.first
                ) {
                    old.firstSeenMs
                } else {
                    nowMs
                }
                matches[key] = Tracked(value.first, value.second, firstSeen)
            }
            return wasActive != countsAt(nowMs).active
        }
    }

    /** 復帰は「消えてから丸2秒」待つ。再出現で予定を取り消す。 */
    class RestoreDelay {
        var deadline: Long? = null
            private set

        fun onActiveChanged(active: Boolean, now: Long) {
            deadline = if (active) null else now + RESTORE_DELAY_MS
        }

        fun canRestore(now: Long): Boolean = deadline?.let { now >= it } == true
    }

    /** 設定画面の診断行へ足す、件数・譲り状態・内訳・診断時刻。 */
    fun diagnosticSuffix(
        counts: Counts?,
        yielding: Boolean,
        details: List<Detail> = emptyList(),
        diagnosticTime: String? = null
    ): String =
        if (counts == null) {
            "他アプリのライブ通知 未確認（リスナー未接続）・" +
                "譲り ${if (yielding) "あり" else "なし"}"
        } else diagnosticSuffixKnown(
            counts, yielding, details, diagnosticTime
        )

    private fun diagnosticSuffixKnown(
        counts: Counts,
        yielding: Boolean,
        details: List<Detail>,
        diagnosticTime: String?
    ): String =
        "他アプリのライブ通知 ${counts.total}件" +
            "（主判定 ${counts.primary}件／予備判定 ${counts.fallback}件" +
            if (counts.fallbackExpired > 0) {
                "・期限切れ予備 ${counts.fallbackExpired}件"
            } else {
                ""
            } +
            "／ナビ ${counts.navigation}件／進捗 ${counts.progress}件）・" +
            "譲り ${if (yielding) "あり" else "なし"}" +
            if (details.isEmpty()) {
                ""
            } else {
                "・内訳 " + details.take(3)
                    .joinToString("／") { it.diagnosticText() } +
                    if (details.size > 3) {
                        "ほか${details.size - 3}件"
                    } else {
                        ""
                    }
            } +
            if (diagnosticTime.isNullOrBlank()) {
                ""
            } else {
                "・診断 $diagnosticTime"
            }
}
