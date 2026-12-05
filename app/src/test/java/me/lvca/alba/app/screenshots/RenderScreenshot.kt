package me.lvca.alba.app.screenshots

import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.RoborazziTaskType
import com.github.takahirom.roborazzi.captureScreenRoboImage

/**
 * Writes the screen to `build/screenshots/<variant>/<name>.png` on every run, whatever Roborazzi mode Gradle was given,
 * and never compares it with anything. CI's screenshot report diffs these against the pull request's base.
 */
internal fun renderScreenshot(variant: String, name: String) {
    captureScreenRoboImage("build/screenshots/$variant/$name.png", roborazziOptions = render)
}

private val render = RoborazziOptions(taskType = RoborazziTaskType.Record)
