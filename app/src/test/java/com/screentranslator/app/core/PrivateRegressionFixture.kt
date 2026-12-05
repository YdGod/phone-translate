package com.screentranslator.app.core

import java.io.File
import org.junit.Assume.assumeTrue

internal fun privateRegressionFixture(name: String): File {
    val fixture = sequenceOf(File("src/androidTest/assets", name), File("app/src/androidTest/assets", name))
        .firstOrNull(File::isFile)
    assumeTrue("Private test fixture is absent from this checkout: $name", fixture != null)
    return checkNotNull(fixture)
}
