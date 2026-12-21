package host.vorv.appbuild

/**
 * The steps of one app job, made from the plan the model itself produced.
 *
 * One job is no longer one reply: the plan names the screens and the files, and
 * every screen and every file gets its own step and its own model call. The
 * fixed steps around them are app code's: the plan call, the read of what is
 * already there, the shell, the build and the phone test.
 *
 * The order matters. The plan comes first because the project folder's name
 * comes from it. The read comes before the shell because the shell writes, and
 * nothing may be written before it is read. The screen steps come before the
 * screen content because a layout can be checked for its ids without compiling.
 */
object JobSteps {

    fun forPlan(plan: AppPlan): List<JobStep> {
        val out = mutableListOf<JobStep>()
        out += JobStep("plan", "plan the app: name, screens and files")
        out += JobStep("read", "read the project and say what each file does")
        if (plan.modelOwned) {
            // Order 11: the model writes every app file itself, one model call
            // per file. App code writes only the build plumbing (manifest and
            // resources), not the app's classes or its screen layouts.
            out += JobStep("shell", "write the build files: manifest, resources, icon")
            for (file in plan.files) {
                out += JobStep("file:$file", "the file $file written by the model")
            }
            out += JobStep("build", "build the APK")
            out += JobStep("test", "install it and tap through the screens")
            return out
        }
        out += JobStep("shell", "write the shell: manifest, activities, store, resources, icon")
        for (screen in plan.screens) {
            out += JobStep("screen:${screen.id}", "screen ${screen.id} (${screen.title}): its layout")
        }
        out += JobStep("content:${AppPlan.REQUIRED_FILE}", "the screen content: ${AppPlan.REQUIRED_FILE}")
        for (file in plan.files) {
            if (file == AppPlan.REQUIRED_FILE) continue
            if (plan.screens.any { plan.layoutFor(it) == file }) continue
            out += JobStep("file:$file", "the file $file")
        }
        out += JobStep("build", "build the APK")
        out += JobStep("test", "install it and tap through the screens")
        return out
    }
}
