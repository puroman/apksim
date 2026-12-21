package dev.apksim.composeapp

import android.icu.text.DateFormat
import android.icu.text.DateFormatSymbols
import android.icu.text.DateTimePatternGenerator
import android.icu.text.DecimalFormat
import android.icu.text.DecimalFormatSymbols
import android.icu.text.NumberFormat
import android.icu.util.Calendar
import android.icu.util.GregorianCalendar
import android.os.Build
import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Locale
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * libcore's locale tables (LocaleData, SimpleDateFormatData, DecimalFormatData) are hidden API that older code reads by
 * reflection. They reached sun.util.locale, which a JVM's java.base keeps to itself, so LocaleData's class failed to
 * initialize and the other two with it (issue 1078). Their values are ICU's; checked against android.icu's public API
 * and, for what differs most between locales, against CLDR's values written out.
 */
@RunWith(AndroidJUnit4::class)
class LocaleDataTest {
  @Before fun onApksim() = assumeTrue("hidden API", Build.FINGERPRINT == "robolectric")

  // Right to left (ar, he, fa, ur), a default calendar that is not Gregorian (fa, th, ar-SA), other digits (ar-EG, fa,
  // mr), a first day of the week and a numbering system asked for in the tag.
  private val tags = listOf("en-US", "en-GB", "fr-FR", "de-DE", "ja-JP", "ja-JP-u-ca-japanese", "zh-TW", "pt-BR",
    "ru-RU", "ar-EG", "ar-SA", "he-IL", "fa-IR", "ur-PK", "th-TH", "mr-IN", "en-US-u-fw-mon", "en-US-u-nu-deva", "und")

  private fun data(cls: String, factory: String, locale: Locale): Any =
    Class.forName("libcore.icu.$cls").getMethod(factory, Locale::class.java).invoke(null, locale)!!

  private fun localeData(tag: String) = data("LocaleData", "get", Locale.forLanguageTag(tag))

  private fun Any.field(name: String): Any? = javaClass.getField(name).get(this)

  private fun Any.call(name: String): Any? = javaClass.getMethod(name).invoke(this)

  private fun Any.pattern(name: String, style: Int): String =
    javaClass.getMethod(name, Int::class.javaPrimitiveType).invoke(this, style) as String

  @Test
  fun namesAndWeekMatchIcu() {
    for (tag in tags) {
      val locale = Locale.forLanguageTag(tag)
      val data = localeData(tag)
      val symbols = DateFormatSymbols(GregorianCalendar::class.java, locale)
      val week = Calendar.getInstance(locale)
      assertEquals(tag, if (tag.contains("-fw-")) Calendar.MONDAY else week.firstDayOfWeek, data.field("firstDayOfWeek"))
      assertEquals(tag, week.minimalDaysInFirstWeek, data.field("minimalDaysInFirstWeek"))
      assertArrayEquals(tag, symbols.amPmStrings, data.field("amPm") as Array<*>)
      assertArrayEquals(tag, symbols.eras, data.field("eras") as Array<*>)
      val widths = mapOf("long" to DateFormatSymbols.WIDE, "short" to DateFormatSymbols.ABBREVIATED, "tiny" to DateFormatSymbols.NARROW)
      for ((name, width) in widths) {
        for ((form, context) in mapOf("" to DateFormatSymbols.FORMAT, "StandAlone" to DateFormatSymbols.STANDALONE)) {
          assertArrayEquals("$tag $name$form", symbols.getMonths(context, width), data.field("$name${form}MonthNames") as Array<*>)
          assertArrayEquals("$tag $name$form", symbols.getWeekdays(context, width), data.field("$name${form}WeekdayNames") as Array<*>)
        }
      }
    }
  }

  @Test
  fun namesAndWeekMatchCldr() {
    fun check(tag: String, firstDay: Int, minimalDays: Int, january: String, sunday: String) {
      val data = localeData(tag)
      assertEquals(tag, listOf<Any?>(firstDay, minimalDays, january, sunday), listOf(data.field("firstDayOfWeek"),
        data.field("minimalDaysInFirstWeek"), (data.field("longMonthNames") as Array<*>)[0],
        (data.field("longWeekdayNames") as Array<*>)[Calendar.SUNDAY]))
    }
    check("en-US", Calendar.SUNDAY, 1, "January", "Sunday")
    check("en-US-u-fw-mon", Calendar.MONDAY, 1, "January", "Sunday")
    check("fr-FR", Calendar.MONDAY, 4, "janvier", "dimanche")
    check("ar-EG", Calendar.SATURDAY, 1, "يناير", "الأحد")
    check("he-IL", Calendar.SUNDAY, 1, "ינואר", "יום ראשון")
    check("fa-IR", Calendar.SATURDAY, 1, "ژانویهٔ", "یکشنبه")
    check("th-TH", Calendar.SUNDAY, 1, "มกราคม", "วันอาทิตย์")
  }

  @Test
  fun datePatternsMatchIcu() {
    val styles = listOf(DateFormat.FULL, DateFormat.LONG, DateFormat.MEDIUM, DateFormat.SHORT)
    for (tag in tags) {
      val locale = Locale.forLanguageTag(tag)
      val data = data("SimpleDateFormatData", "getInstance", locale)
      for (style in styles) {
        val icu = DateFormat.getDateInstance(GregorianCalendar(locale), style, locale) as android.icu.text.SimpleDateFormat
        assertEquals("$tag $style", icu.toPattern(), data.pattern("getDateFormat", style))
      }
    }
  }

  private fun time(tag: String) =
    data("SimpleDateFormatData", "getInstance", Locale.forLanguageTag(tag)).pattern("getTimeFormat", DateFormat.SHORT)

  @Test
  fun timePatternsFollowTheLocaleAndTheUsersSetting() {
    val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
    val before = Settings.System.getString(resolver, Settings.System.TIME_12_24)
    try {
      Settings.System.putString(resolver, Settings.System.TIME_12_24, null)
      // A plain space for English, as libcore has it for apps that parse the text; ICU's is a narrow no-break space.
      assertEquals("h:mm a", time("en-US"))
      assertEquals("HH:mm", time("fr-FR"))
      assertEquals("H:mm", time("fa-IR"))
      assertEquals("h:mm a", time("ar-EG").replace('\u202f', ' '))
      Settings.System.putString(resolver, Settings.System.TIME_12_24, "24")
      assertEquals("HH:mm", time("en-US"))
      Settings.System.putString(resolver, Settings.System.TIME_12_24, "12")
      assertEquals("h:mm a", time("fr-FR").replace('\u202f', ' '))
    } finally {
      Settings.System.putString(resolver, Settings.System.TIME_12_24, before)
    }
  }

  @Test
  fun patternsOfASkeletonMatchIcu() {
    val best = Class.forName("libcore.icu.ICU").getMethod("getBestDateTimePattern", String::class.java, Locale::class.java)
    for (tag in tags) {
      val locale = Locale.forLanguageTag(tag)
      for (skeleton in listOf("jmm", "Hm", "yMMMd", "yMMMMEEEEd", "yMMMM", "MMMd")) {
        assertEquals("$tag $skeleton", DateTimePatternGenerator.getInstance(locale).getBestPattern(skeleton), best.invoke(null, skeleton, locale))
      }
    }
    assertEquals("d MMM y", best.invoke(null, "yMMMd", Locale.FRANCE))
  }

  @Test
  fun numberSymbolsMatchIcu() {
    for (tag in tags) {
      val locale = Locale.forLanguageTag(tag)
      val data = data("DecimalFormatData", "getInstance", locale)
      val symbols = DecimalFormatSymbols.getInstance(locale)
      assertEquals(tag, symbols.zeroDigit, data.call("getZeroDigit"))
      assertEquals(tag, symbols.decimalSeparator, data.call("getDecimalSeparator"))
      assertEquals(tag, symbols.groupingSeparator, data.call("getGroupingSeparator"))
      assertEquals(tag, symbols.percentString, data.call("getPercent"))
      assertEquals(tag, symbols.minusSignString, data.call("getMinusSign"))
      assertEquals(tag, symbols.infinity, data.call("getInfinity"))
      assertEquals(tag, symbols.naN, data.call("getNaN"))
      assertEquals(tag, (NumberFormat.getInstance(locale) as DecimalFormat).toPattern(), data.call("getNumberPattern"))
      assertEquals(tag, (NumberFormat.getPercentInstance(locale) as DecimalFormat).toPattern(), data.call("getPercentPattern"))
    }
    val egypt = data("DecimalFormatData", "getInstance", Locale.forLanguageTag("ar-EG"))
    assertEquals('٠', egypt.call("getZeroDigit"))
    assertEquals('٫', egypt.call("getDecimalSeparator"))
  }
}
