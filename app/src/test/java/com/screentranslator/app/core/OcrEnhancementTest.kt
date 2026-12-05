package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OcrEnhancementTest {
    @Test fun chromaticLettersWithAlmostEqualLuminanceGainChannelContrast() {
        val source=Bitmap.createBitmap(100,140,Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.rgb(95,0,0))
        for(y in 40..85)for(x in 40..55)source.setPixel(x,y,Color.BLUE)
        val input=OcrVariantInput.prepare(source,Rect(0,0,100,140),OcrVariantInput.Mode.COLOR_CHANNEL,1f)
        try { assertTrue(kotlin.math.abs(Color.red(input.bitmap.getPixel(45,60))-Color.red(input.bitmap.getPixel(10,60)))>150) }
        finally { input.close();source.recycle() }
    }

    @Test fun anExtremelyWideInputNeverOverridesThePixelAndDimensionCaps() {
        val source=Bitmap.createBitmap(30_000,10,Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.WHITE)
        val input=OcrVariantInput.prepare(source,Rect(0,0,30_000,10),OcrVariantInput.Mode.INVERT,2f)
        try { assertTrue(input.bitmap.width<=2560); assertTrue(input.bitmap.width.toLong()*input.bitmap.height<=3_000_000) }
        finally { input.close();source.recycle() }
    }

    @Test fun transformedTileMapsCoordinatesBackWithoutChangingOrRecyclingSource() {
        val source=Bitmap.createBitmap(200,300,Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.rgb(20,40,60))
        val input=OcrVariantInput.prepare(source,Rect(40,60,140,260),OcrVariantInput.Mode.INVERT,2f)
        try {
            assertEquals(200,input.bitmap.width); assertEquals(400,input.bitmap.height)
            assertEquals(Rect(50,70,70,90),input.bounds(Rect(20,20,60,60)))
            val geometry=input.geometry(arrayOf(Point(40,20),Point(40,120),Point(20,120),Point(20,20)),Rect(20,20,40,120))
            assertEquals(90f,geometry.rotationDegrees,.01f)
            assertEquals(55f,geometry.centerX,.01f); assertEquals(95f,geometry.centerY,.01f)
            assertEquals(Color.rgb(20,40,60),source.getPixel(70,100))
        } finally { input.close() }
        assertFalse(source.isRecycled); source.recycle()
    }

    @Test fun whiteInkCanBePresentedToTheRecognizerAsDarkInk() {
        val source=Bitmap.createBitmap(60,100,Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.BLACK)
        for(y in 20..40) for(x in 20..30) source.setPixel(x,y,Color.WHITE)
        val input=OcrVariantInput.prepare(source,Rect(0,0,60,100),OcrVariantInput.Mode.INVERT,1f)
        try { assertEquals(Color.BLACK,input.bitmap.getPixel(25,30)); assertEquals(Color.WHITE,input.bitmap.getPixel(5,5)) }
        finally { input.close(); source.recycle() }
    }

    @Test fun localContrastEnhancesLowContrastColorLettersAndBoundsMemory() {
        val source=Bitmap.createBitmap(100,160,Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.rgb(190,180,170))
        for(y in 60..80) for(x in 42..48) source.setPixel(x,y,Color.rgb(150,140,130))
        val input=OcrVariantInput.prepare(source,Rect(0,0,100,160),OcrVariantInput.Mode.LOCAL_CONTRAST,2f)
        try {
            assertTrue(Color.red(input.bitmap.getPixel(86,130)) < Color.red(input.bitmap.getPixel(30,130))-40)
            assertTrue(input.bitmap.width.toLong()*input.bitmap.height<=3_000_000)
            assertEquals(Color.rgb(150,140,130),source.getPixel(43,65))
        } finally { input.close();source.recycle() }
    }

    @Test fun aDarkPageGetsABoundedDeterministicSupplementWithoutDroppingTheBaseline() {
        val source=Bitmap.createBitmap(200,320,Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.BLACK)
        val candidate=candidate("帰りたい",Rect(120,20,145,100),.9f)
        try {
            val first=OcrEnhancement.plan(source,listOf(candidate),"full")
            assertTrue(first.size in 1..3)
            assertEquals(OcrVariantInput.Mode.INVERT,first.first().mode)
            assertEquals("japanese",first.first().script)
            assertEquals(first,OcrEnhancement.plan(source,listOf(candidate),"full"))
            assertTrue(first.all { Rect(0,0,200,320).contains(it.area) })
        } finally { source.recycle() }
    }

    @Test fun fixedScriptIsUsedForSupplementaryPassesWithOrWithoutRecognizedText() {
        val source = Bitmap.createBitmap(200, 320, Bitmap.Config.ARGB_8888)
        try {
            source.eraseColor(Color.BLACK)
            val text = candidate("一段中文", Rect(80, 20, 145, 100), .7f).copy(script = "chinese")
            for (candidates in listOf(emptyList(), listOf(text))) {
                assertTrue(OcrEnhancement.plan(source, candidates, "full").any { it.script == "japanese" })
                for (script in OcrScriptPriority.SCRIPTS) {
                    assertEquals(setOf(script), OcrEnhancement.plan(source, candidates, "full", script).map { it.script }.toSet())
                }
            }
        } finally { source.recycle() }
    }

    @Test fun weakNewTextNeedsAgreementAndConfidentKnownTextIsNotOverwrittenByNoise() {
        val known=candidate("Known sentence",Rect(0,0,180,30),.96f)
        val noise=candidate("Other sentence",Rect(0,0,180,30),.7f)
        assertTrue(OcrEnhancement.accept(listOf(known),listOf(noise),emptyList()).isEmpty())
        val newlyFound=candidate("新しい文字",Rect(10,70,140,100),.74f)
        assertTrue(OcrEnhancement.accept(listOf(known),listOf(newlyFound),emptyList()).isEmpty())
        assertTrue(OcrEnhancement.accept(listOf(known),listOf(newlyFound),listOf(newlyFound.copy(confidence=.01f))).isEmpty())
        assertEquals(listOf(newlyFound),OcrEnhancement.accept(listOf(known),listOf(newlyFound),listOf(newlyFound)))
    }

    @Test fun croppedHighConfidenceFragmentCannotEraseTheRestOfAParagraph() {
        val paragraph=candidate("This is a complete paragraph\nwith another important sentence",Rect(0,0,200,100),.7f)
        val fragment=candidate("This",Rect(0,0,35,20),.99f)
        assertTrue(OcrEnhancement.accept(listOf(paragraph),listOf(fragment),listOf(fragment)).isEmpty())
    }

    private fun candidate(text:String,box:Rect,confidence:Float)=OcrCandidate(ScreenText(text,box,Color.BLACK,Color.WHITE,20f),"japanese",confidence)
}
