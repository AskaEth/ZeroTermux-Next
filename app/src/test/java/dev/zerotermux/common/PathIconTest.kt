package dev.zerotermux.common

import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.vector.VectorPath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PathIconTest {

    @Test
    fun parsesValidMonochromeSvgAndCachesByContent() {
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path d="M4 6.5L5.4 5.1l6.9 6.9-6.9 6.9L4 17.5 9.5 12 4 6.5zM12 17h8v2h-8v-2z"/></svg>"""
        val first = PathIcon.parse(svg)
        assertTrue(first is PathIconResult.Success)
        val vector = (first as PathIconResult.Success).vector
        assertEquals(24f, vector.viewportWidth)
        assertEquals(24f, vector.viewportHeight)
        assertEquals(1, vector.root.size)
        val second = PathIcon.parse(svg)
        assertSame(vector, (second as PathIconResult.Success).vector)
    }

    @Test
    fun parsesEvenOddFillRule() {
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill-rule="evenodd" d="M12 2a10 10 0 1 0 0 20 10 10 0 0 0 0-20zm0 4a6 6 0 1 1 0 12 6 6 0 0 1 0-12z"/></svg>"""
        val result = PathIcon.parse(svg)
        assertTrue(result is PathIconResult.Success)
        val node = (result as PathIconResult.Success).vector.root[0] as VectorPath
        assertEquals(PathFillType.EvenOdd, node.pathFillType)
    }

    @Test
    fun rejectsColorsStylesScriptsExternalRefsAndOtherElements() {
        val cases = listOf(
            // Color attributes on path or svg
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path fill="#ff0000" d="M0 0h24v24H0z"/></svg>""",
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path stroke="black" d="M0 0h24v24H0z"/></svg>""",
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24" fill="currentColor"><path d="M0 0h24v24H0z"/></svg>""",
            // Style / script / other elements
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><style>path{fill:red}</style><path d="M0 0h24v24H0z"/></svg>""",
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><script>alert(1)</script><path d="M0 0h24v24H0z"/></svg>""",
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><rect x="0" y="0" width="24" height="24"/></svg>""",
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><g><path d="M0 0h24v24H0z"/></g></svg>""",
            // External reference / DOCTYPE
            """<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" viewBox="0 0 24 24"><use xlink:href="https://example.com/a.svg#x"/></svg>""",
            """<!DOCTYPE svg><svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path d="M0 0h24v24H0z"/></svg>""",
            // Wrong viewBox
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 48 48"><path d="M0 0h48v48H0z"/></svg>""",
        )
        cases.forEach { svg ->
            val result = PathIcon.parse(svg)
            assertTrue("expected rejection for: $svg", result is PathIconResult.Invalid)
        }
    }

    @Test
    fun rejectsInvalidPathSyntax() {
        val cases = listOf(
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path d=""/></svg>""",
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path d="not a valid path"/></svg>""",
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path d="10 10 L 20 20"/></svg>""",
            """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><path d="M 10 foo"/></svg>""",
        )
        cases.forEach { svg ->
            val result = PathIcon.parse(svg)
            assertTrue("expected path syntax rejection for: $svg", result is PathIconResult.Invalid)
        }
    }
}
