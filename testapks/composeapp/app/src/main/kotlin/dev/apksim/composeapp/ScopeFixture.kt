package dev.apksim.composeapp

/** Which libraries an import is looked up in (testapks/loader-fixture/scopefixture.c). */
object ScopeFixture {
  /** The libraries the one that asks finds, or must not find, and then that one. */
  fun load() {
    System.loadLibrary("scopeneeded")
    System.loadLibrary("scopeglobal")
    System.loadLibrary("scopeother")
    System.loadLibrary("scopeuser")
  }

  @JvmStatic external fun check(): String

  fun loadLoose() = System.loadLibrary("scopeloose")

  @JvmStatic external fun callWhatIsData(): Int

  @JvmStatic external fun hasTyped(): Boolean

  @JvmStatic external fun hasShown(): Boolean

  fun loadLate() = System.loadLibrary("scopelate")

  @JvmStatic external fun lateFindsThePlugins(): Boolean
}
