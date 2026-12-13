package host.vorv.appbuild

/** The five-screen plan slice 2 tests share: launcher, two flows, two extras. */
internal fun fiveScreenPlan(): AppPlan = AppPlan(
    name = "Notes",
    slug = "notes",
    screens = listOf(
        AppScreen("home", "My notes"),
        AppScreen("add", "New note"),
        AppScreen("detail", "One note"),
        AppScreen("extra_1", "About"),
        AppScreen("extra_2", "Settings"),
    ),
    dataFields = listOf("title", "body"),
    files = listOf(
        "Screens.kt",
        "res/layout/activity_home.xml",
        "res/values/model.xml",
        "Manifest.extra.xml",
        "ExtraInfo.kt",
    ),
)

internal fun fiveScreenJson(): String = """
    {"name":"Notes","slug":"notes","screens":[
      {"id":"home","title":"My notes"},
      {"id":"add","title":"New note"},
      {"id":"detail","title":"One note"},
      {"id":"extra_1","title":"About"},
      {"id":"extra_2","title":"Settings"}],
     "data_fields":["title","body"],
     "files":["Screens.kt","res/layout/activity_home.xml","res/values/model.xml","Manifest.extra.xml","ExtraInfo.kt"]}
""".trimIndent()
