package io.github.zapretkvn.clientreports

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/** The words of «Качество сервера» and of the history of breaks; the same as Windows `MainVM.Breaks`. */
object BreakWords {
    private val MOMENT = DateTimeFormatter.ofPattern("dd.MM, HH:mm", Locale.ROOT)
    private val RU = Locale.forLanguageTag("ru")

    fun moment(atMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String = MOMENT.format(Instant.ofEpochMilli(atMillis).atZone(zone))

    fun length(seconds: Double): String = when {
        seconds < 90 -> "${seconds.roundToInt()} с"
        seconds < 5400 -> "${(seconds / 60).roundToInt()} мин"
        else -> String.format(RU, "%.1f ч", seconds / 3600).replace(",0", "")
    }

    fun end(b: LineBreak): String = when (b.end) {
        BreakEnd.CameBack -> "Восстановилось само"
        BreakEnd.OtherServer -> "Перешли на «${b.to}»"
        BreakEnd.OwnNetwork -> "Пропал ваш интернет"
        BreakEnd.Reconnected -> "Приложение переподключилось"
        BreakEnd.SwitchedOff -> "VPN выключен"
        BreakEnd.Unknown -> "Причина неизвестна"
    }

    fun times(n: Int): String = when {
        n % 100 in 11..14 -> "$n обрывов"
        n % 10 == 1 -> "$n обрыв"
        n % 10 in 2..4 -> "$n обрыва"
        else -> "$n обрывов"
    }

    /** People are told, not breaks an hour: «1,4 в час» reads as «mine breaks every hour». */
    fun rows(q: LineQuality): List<Pair<String, String>> = buildList {
        q.peoplePct?.let { people ->
            add((if (q.peopleHours == null || q.peopleHours == 24) "За сутки обрыв был" else "За ${q.peopleHours} ч обрыв был") to (if (people == 0) "ни у кого" else "у $people из 100"))
        }
        q.delayMillis?.let { add("Задержка" to "$it мс") }
        q.lossPct?.let { add("Потери" to String.format(RU, "%.1f", it).removeSuffix(",0") + " %") }
        q.speedMbit?.let { add("Скорость сервера" to "$it Мбит/с") }
        when (q.video) {
            "good" -> add("Видео" to "идёт без остановок")
            "fair" -> add("Видео" to "иногда останавливается")
            "poor" -> add("Видео" to "часто останавливается")
        }
    }

    fun level(q: LineQuality): String = when (q.level) {
        "good" -> "хорошее"
        "fair" -> "среднее"
        else -> "плохое"
    }
}
