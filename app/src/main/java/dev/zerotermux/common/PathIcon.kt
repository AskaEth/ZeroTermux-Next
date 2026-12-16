package dev.zerotermux.common

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp
import org.w3c.dom.Attr
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.ErrorHandler
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import java.io.IOException
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException

/**
 * Result of parsing a plugin's monochrome 24x24 SVG icon into an [ImageVector].
 */
internal sealed interface PathIconResult {
    data class Success(val vector: ImageVector) : PathIconResult
    data class Invalid(val reason: String) : PathIconResult
}

/**
 * Parses and caches single-color 24x24 SVG icons whose only drawing elements are `<path d="…">`
 * (optionally with `fill-rule="evenodd"` or `"nonzero"`). Colors, `<style>`, `<script>`,
 * external references, and any other elements are rejected so the app can tint the icon with
 * the active theme color.
 */
internal object PathIcon {
    private const val SVG_NS = "http://www.w3.org/2000/svg"
    private const val XMLNS_NS = "http://www.w3.org/2000/xmlns/"
    private const val EXPECTED_VIEW_BOX = "0 0 24 24"
    private const val MAX_SVG_CHARS = 64 * 1024
    private const val CACHE_CAPACITY = 256

    private val cacheLock = Any()
    private val cache = object : LinkedHashMap<String, PathIconResult>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PathIconResult>): Boolean =
            size > CACHE_CAPACITY
    }

    private val whitespaceRegex = Regex("\\s+")
    private val pathCommandPattern = Regex("^[MmLlHhVvCcSsQqTtAaZz0-9.,+\\-eE\\s]+$")

    /** Parses [svg] and caches the outcome by exact file content. */
    fun parse(svg: String): PathIconResult {
        if (svg.isBlank()) return PathIconResult.Invalid("icon SVG is empty")
        if (svg.length > MAX_SVG_CHARS) {
            return PathIconResult.Invalid("icon SVG exceeds $MAX_SVG_CHARS characters")
        }
        synchronized(cacheLock) {
            cache[svg]?.let { return it }
        }
        val parsed = parseUncached(svg)
        synchronized(cacheLock) {
            cache[svg] = parsed
        }
        return parsed
    }

    /** Returns the parsed [ImageVector] for [svg], or null if invalid. */
    fun parseOrNull(svg: String): ImageVector? = (parse(svg) as? PathIconResult.Success)?.vector

    private fun parseUncached(svg: String): PathIconResult {
        if (svg.contains("<!DOCTYPE", ignoreCase = true) || svg.contains("<!ENTITY", ignoreCase = true)) {
            return PathIconResult.Invalid("DTD and entity declarations are not allowed")
        }
        val document = try {
            val factory = newSecureFactory()
            val builder = factory.newDocumentBuilder()
            builder.setEntityResolver { _, _ -> InputSource(StringReader("")) }
            builder.setErrorHandler(ThrowingErrorHandler)
            builder.parse(InputSource(StringReader(svg)))
        } catch (e: ParserConfigurationException) {
            return PathIconResult.Invalid("XML parser configuration failed: ${e.message}")
        } catch (e: SAXException) {
            return PathIconResult.Invalid("invalid XML: ${e.message}")
        } catch (e: IOException) {
            return PathIconResult.Invalid("failed to read SVG: ${e.message}")
        }

        val root = document.documentElement
            ?: return PathIconResult.Invalid("missing <svg> root element")
        val rootName = localNameOf(root)
        if (rootName != "svg" || !isAllowedSvgNamespace(root.namespaceURI)) {
            return PathIconResult.Invalid("root element must be <svg>")
        }

        var viewBox: String? = null
        val rootAttrs = root.attributes
        for (i in 0 until rootAttrs.length) {
            val attr = rootAttrs.item(i) as? Attr ?: continue
            if (isNamespaceAttr(attr)) continue
            val attrName = localNameOf(attr)
            if (attrName != "viewBox" || !attr.namespaceURI.isNullOrEmpty()) {
                return PathIconResult.Invalid("unsupported attribute '${attr.name}' on <svg>")
            }
            viewBox = attr.value
        }
        val normalizedViewBox = viewBox?.trim()?.replace(whitespaceRegex, " ")
        if (normalizedViewBox != EXPECTED_VIEW_BOX) {
            return PathIconResult.Invalid("viewBox must be \"$EXPECTED_VIEW_BOX\"")
        }

        val parsedPaths = mutableListOf<ParsedPath>()
        val children = root.childNodes
        for (i in 0 until children.length) {
            val node = children.item(i)
            when (node.nodeType) {
                Node.COMMENT_NODE -> Unit
                Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> {
                    if (!node.nodeValue.isNullOrBlank()) {
                        return PathIconResult.Invalid("unexpected text content in <svg>")
                    }
                }
                Node.ELEMENT_NODE -> {
                    val element = node as Element
                    val childName = localNameOf(element)
                    if (childName != "path" || !isAllowedSvgNamespace(element.namespaceURI)) {
                        return PathIconResult.Invalid("unsupported element '<$childName>'")
                    }
                    when (val pathResult = parsePathElement(element)) {
                        is PathParseOutcome.Valid -> parsedPaths += pathResult.path
                        is PathParseOutcome.Error -> return PathIconResult.Invalid(pathResult.reason)
                    }
                }
                else -> return PathIconResult.Invalid("unsupported XML node inside <svg>")
            }
        }

        if (parsedPaths.isEmpty()) {
            return PathIconResult.Invalid("<svg> must contain at least one <path>")
        }

        val builder = ImageVector.Builder(
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
        )
        for (path in parsedPaths) {
            builder.addPath(
                pathData = path.nodes,
                pathFillType = path.fillType,
                fill = SolidColor(Color.Black),
            )
        }
        return PathIconResult.Success(builder.build())
    }

    private fun parsePathElement(element: Element): PathParseOutcome {
        val children = element.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            when (child.nodeType) {
                Node.COMMENT_NODE -> Unit
                Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> {
                    if (!child.nodeValue.isNullOrBlank()) {
                        return PathParseOutcome.Error("unexpected text content in <path>")
                    }
                }
                Node.ELEMENT_NODE -> {
                    val name = localNameOf(child as Element)
                    return PathParseOutcome.Error("unsupported element '<$name>' inside <path>")
                }
                else -> return PathParseOutcome.Error("unsupported XML node inside <path>")
            }
        }

        var pathData: String? = null
        var fillType = PathFillType.NonZero
        val attrs = element.attributes
        for (i in 0 until attrs.length) {
            val attr = attrs.item(i) as? Attr ?: continue
            if (isNamespaceAttr(attr)) continue
            if (!attr.namespaceURI.isNullOrEmpty()) {
                return PathParseOutcome.Error("unsupported attribute '${attr.name}' on <path>")
            }
            when (localNameOf(attr)) {
                "d" -> pathData = attr.value
                "fill-rule" -> {
                    fillType = when (attr.value.trim()) {
                        "evenodd" -> PathFillType.EvenOdd
                        "nonzero" -> PathFillType.NonZero
                        else -> return PathParseOutcome.Error("unsupported fill-rule '${attr.value}' on <path>")
                    }
                }
                else -> return PathParseOutcome.Error("unsupported attribute '${attr.name}' on <path>")
            }
        }

        val d = pathData?.trim()
        if (d.isNullOrEmpty()) {
            return PathParseOutcome.Error("<path> is missing a non-empty 'd' attribute")
        }
        if (!pathCommandPattern.matches(d) || (d[0] != 'M' && d[0] != 'm')) {
            return PathParseOutcome.Error("invalid path syntax in <path>")
        }
        val nodes = try {
            PathParser().parsePathString(d).toNodes()
        } catch (e: IllegalArgumentException) {
            return PathParseOutcome.Error("invalid path syntax: ${e.message}")
        } catch (e: IndexOutOfBoundsException) {
            return PathParseOutcome.Error("invalid path syntax: ${e.message}")
        }
        if (nodes.isEmpty()) {
            return PathParseOutcome.Error("path produced no drawing commands")
        }
        return PathParseOutcome.Valid(ParsedPath(nodes, fillType))
    }

    private fun newSecureFactory(): DocumentBuilderFactory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isExpandEntityReferences = false
        try {
            isXIncludeAware = false
        } catch (_: UnsupportedOperationException) {
            // Android's DocumentBuilderFactory does not implement XInclude and throws on the setter.
        }
        isIgnoringComments = true
        setFeatureSafe(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        setFeatureSafe("http://apache.org/xml/features/disallow-doctype-decl", true)
        setFeatureSafe("http://xml.org/sax/features/external-general-entities", false)
        setFeatureSafe("http://xml.org/sax/features/external-parameter-entities", false)
        setFeatureSafe("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
    }

    private fun DocumentBuilderFactory.setFeatureSafe(name: String, value: Boolean) {
        try {
            setFeature(name, value)
        } catch (_: ParserConfigurationException) {
            // Android's XML parser does not implement all Apache Xerces features; DTD strings and
            // external entity resolution are also blocked explicitly above.
        }
    }

    private fun isAllowedSvgNamespace(namespaceUri: String?): Boolean =
        namespaceUri.isNullOrEmpty() || namespaceUri == SVG_NS

    private fun isNamespaceAttr(attr: Attr): Boolean =
        attr.namespaceURI == XMLNS_NS || attr.name == "xmlns" || attr.name.startsWith("xmlns:")

    private fun localNameOf(node: Node): String = node.localName ?: node.nodeName

    private data class ParsedPath(val nodes: List<PathNode>, val fillType: PathFillType)

    private sealed interface PathParseOutcome {
        data class Valid(val path: ParsedPath) : PathParseOutcome
        data class Error(val reason: String) : PathParseOutcome
    }

    private object ThrowingErrorHandler : ErrorHandler {
        override fun warning(exception: SAXParseException) = Unit
        override fun error(exception: SAXParseException) = throw exception
        override fun fatalError(exception: SAXParseException) = throw exception
    }
}
