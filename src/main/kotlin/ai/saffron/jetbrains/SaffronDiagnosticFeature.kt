package ai.saffron.jetbrains

import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.util.text.StringUtil
import com.redhat.devtools.lsp4ij.LSPIJUtils
import com.redhat.devtools.lsp4ij.client.features.LSPDiagnosticFeature
import org.eclipse.lsp4j.Diagnostic

/**
 * Draws the server's accessibility marks (saffron-ai 1.7.0) as a dotted line under the step, with their words on hover.
 * LSP4IJ makes a hint a weak warning, which is listed and counted among the file's problems, and the test file has none.
 * Every other diagnostic is LSP4IJ's to draw.
 */
internal class SaffronDiagnosticFeature : LSPDiagnosticFeature() {
    override fun createAnnotation(diagnostic: Diagnostic, document: Document, fixes: List<IntentionAction>, holder: AnnotationHolder) {
        if (diagnostic.code?.left != ACCESSIBILITY_MARK) return super.createAnnotation(diagnostic, document, fixes, holder)
        val range = LSPIJUtils.toTextRange(diagnostic.range, document) ?: return
        val message = getMessage(diagnostic)
        holder.newAnnotation(HighlightSeverity.INFORMATION, message)
            // Escaped: it holds names and words of the app's page. Its lines are lines.
            .tooltip("<html>${StringUtil.escapeXmlEntities(message).replace("\n", "<br>")}</html>")
            .range(range)
            // By its key, whose colours are in resources/colors: LSP4IJ passes no other attributes on.
            .textAttributes(MARK)
            .create()
    }

    internal companion object {
        /** The code the language server gives an accessibility mark. */
        const val ACCESSIBILITY_MARK = "accessibility"
        val MARK: TextAttributesKey = TextAttributesKey.createTextAttributesKey("SAFFRON_ACCESSIBILITY_MARK")
    }
}
