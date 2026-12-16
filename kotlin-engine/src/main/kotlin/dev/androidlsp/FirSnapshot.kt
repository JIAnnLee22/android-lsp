@file:OptIn(
    org.jetbrains.kotlin.fir.symbols.SymbolInternals::class,
    org.jetbrains.kotlin.fir.expressions.UnresolvedExpressionTypeAccess::class,
    org.jetbrains.kotlin.psi.KtPsiInconsistencyHandling::class,
)

package dev.androidlsp

import org.jetbrains.kotlin.KtPsiSourceElement
import org.jetbrains.kotlin.com.intellij.openapi.util.TextRange
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.PsiErrorElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.diagnostics.KtDiagnostic
import org.jetbrains.kotlin.diagnostics.KtDiagnosticWithSource
import org.jetbrains.kotlin.fir.FirElement
import org.jetbrains.kotlin.fir.declarations.FirDeclaration
import org.jetbrains.kotlin.fir.declarations.FirFile
import org.jetbrains.kotlin.fir.declarations.FirResolvePhase
import org.jetbrains.kotlin.fir.resolve.calls.fullyExpandedClass
import org.jetbrains.kotlin.fir.expressions.FirExpression
import org.jetbrains.kotlin.fir.expressions.FirResolvedQualifier
import org.jetbrains.kotlin.fir.expressions.FirSmartCastExpression
import org.jetbrains.kotlin.fir.pipeline.SingleModuleFrontendOutput
import org.jetbrains.kotlin.fir.references.FirResolvedErrorReference
import org.jetbrains.kotlin.fir.references.FirResolvedNamedReference
import org.jetbrains.kotlin.fir.resolve.scope
import org.jetbrains.kotlin.fir.resolve.toSymbol
import org.jetbrains.kotlin.fir.scopes.CallableCopyTypeCalculator
import org.jetbrains.kotlin.fir.symbols.FirBasedSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirCallableSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirClassLikeSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirConstructorSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirFunctionSymbol
import org.jetbrains.kotlin.fir.symbols.impl.FirTypeParameterSymbol
import org.jetbrains.kotlin.fir.types.ConeErrorType
import org.jetbrains.kotlin.fir.types.ConeRigidType
import org.jetbrains.kotlin.fir.types.FirResolvedTypeRef
import org.jetbrains.kotlin.fir.types.approximateIntegerLiteralType
import org.jetbrains.kotlin.fir.types.renderReadableWithFqNames
import org.jetbrains.kotlin.fir.types.typeContext
import org.jetbrains.kotlin.fir.unwrapFakeOverrides
import org.jetbrains.kotlin.fir.visibilityChecker
import org.jetbrains.kotlin.fir.visitors.FirVisitorVoid
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtConstructor
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtNullableType
import org.jetbrains.kotlin.psi.KtPsiUtil
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtTypeReference
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.renderer.render
import java.nio.file.Path
import java.util.IdentityHashMap

/** K2's compiler frontend is not the standalone Analysis API. Never let its symbols escape this snapshot. */
internal class FirSnapshot(
    private val inputs: Map<Path, SourceText>,
    private val output: SingleModuleFrontendOutput,
) {
    private val sourceByPsi: Map<PsiElement, SourceText> = inputs.values.associateBy { it.psi }
    private val treeByPath = output.fir.associateBy { file -> sourceByPsi.getValue((file.source as KtPsiSourceElement).psi).path }
    private val fileQueries = mutableMapOf<Path, Queries>()

    fun analysis(diagnostics: List<KtDiagnostic>): KotlinAnalysis {
        val issues = inputs.mapValues { (_, source) ->
            PsiTreeUtil.collectElementsOfType(source.psi, PsiErrorElement::class.java)
                .mapTo(mutableListOf()) { error ->
                    Issue(source.span(error.textRange), "SYNTAX", error.errorDescription)
                }
        }
        for (diagnostic in diagnostics.filterIsInstance<KtDiagnosticWithSource>()) {
            if (!diagnostic.isValid) continue
            val file = (diagnostic.element as? KtPsiSourceElement)?.psi?.containingFile ?: continue
            val source = sourceByPsi[file] ?: continue
            for (range in diagnostic.textRanges) {
                issues.getValue(source.path).add(Issue(source.span(range), diagnostic.factoryName, diagnostic.renderMessage()))
            }
        }
        return KotlinAnalysis(issues.mapValues { (_, values) ->
            values.distinct().sortedWith(compareBy({ it.span.start }, { it.span.end }, { it.code }))
        }, ::query)
    }

    private fun query(path: Path, offset: Int): Answer {
        val source = inputs[path] ?: return Answer()
        val caret = source.psiOffset(offset) ?: return Answer()
        val file = fileQueries.getOrPut(path) { Queries(treeByPath.getValue(path)) }
        val sites = listOfNotNull(source.psi.findElementAt(caret), source.psi.findElementAt(caret - 1))
            .asSequence().flatMap { generateSequence(it) { element -> element.parent } }.distinct().toList()
        val symbol = sites.filterIsInstance<KtSimpleNameExpression>().firstNotNullOfOrNull { file.symbols[it] }
        val completion = sites.filterIsInstance<KtQualifiedExpression>().firstNotNullOfOrNull { memberSite(it, caret) }
        return Answer(
            completion?.let { candidates(source, file, it) }.orEmpty(),
            listOfNotNull(symbol?.let(::definition)),
            when (symbol) {
                is FirCallableSymbol<*> -> description(symbol)
                is FirClassLikeSymbol<*> -> symbol.classId.asSingleFqName().asString()
                is FirTypeParameterSymbol -> symbol.name.render()
                else -> null
            },
        )
    }

    private fun candidates(source: SourceText, file: Queries, site: MemberSite): List<Candidate> {
        val receiver = file.expressions[site.receiver] ?: file.expressions[KtPsiUtil.deparenthesize(site.receiver)] ?: return emptyList()
        val expression = receiver.expression.let {
            if (it is FirSmartCastExpression && !it.isStable) it.originalExpression else it
        }
        val session = output.session
        val scopeSession = output.scopeSession
        val isStatic = expression is FirResolvedQualifier && !expression.canBeValue
        val qualifierClass = if (isStatic) expression.symbol?.fir?.fullyExpandedClass(session) else null
        val scope = if (isStatic) {
            qualifierClass?.scopeProvider?.getStaticCallableMemberScope(qualifierClass, session, scopeSession)
        } else {
            val type = expression.coneTypeOrNull?.approximateIntegerLiteralType() ?: return emptyList()
            if (type is ConeErrorType || !site.safe && type is ConeRigidType && with(session.typeContext) { type.isMarkedNullable() }) {
                return emptyList()
            }
            type.scope(session, scopeSession, CallableCopyTypeCalculator.DoNothing, FirResolvePhase.STATUS)
        } ?: return emptyList()
        val replacement = source.span(site.range)
        val result = mutableListOf<Candidate>()
        fun collect(symbol: FirCallableSymbol<*>) {
            val declaration = symbol.fir
            if (declaration.receiverParameter != null || declaration.contextParameters.isNotEmpty()) return
            if (session.visibilityChecker.isVisible(
                    declaration, session, file.fir, receiver.containers,
                    dispatchReceiver = expression.takeUnless { isStatic }, staticQualifierClassForCallable = qualifierClass,
                )
            ) {
                result += Candidate(symbol.name.render(), description(symbol), replacement)
            }
        }
        for (name in scope.getCallableNames()) {
            if (name.isSpecial || !name.asString().startsWith(site.prefix)) continue
            scope.processPropertiesByName(name, ::collect)
            scope.processFunctionsByName(name, ::collect)
        }
        return result.distinct().sortedWith(compareBy({ it.label }, { it.detail }))
    }

    private fun definition(symbol: FirBasedSymbol<*>): Target? {
        val declaration = if (symbol is FirCallableSymbol<*>) symbol.fir.unwrapFakeOverrides() else symbol.fir
        val psi = (declaration.source as? KtPsiSourceElement)?.psi
            ?: ((symbol as? FirConstructorSymbol)?.callableId?.classId?.toSymbol(output.session)?.source as? KtPsiSourceElement)?.psi
            ?: return null
        val source = sourceByPsi[psi.containingFile] ?: return null
        val anchor = when (psi) {
            is KtConstructor<*> -> psi.getConstructorKeyword() ?: psi.getContainingClassOrObject().nameIdentifier
            is KtNamedDeclaration -> psi.nameIdentifier
            else -> null
        } ?: return null
        return Target(source.path, source.span(anchor.textRange))
    }

    private fun description(symbol: FirCallableSymbol<*>): String {
        val name = (symbol as? FirConstructorSymbol)?.callableId?.classId?.shortClassName ?: symbol.name
        val params = (symbol as? FirFunctionSymbol<*>)?.valueParameterSymbols?.joinToString(", ", "(", ")") {
            "${it.name.render()}: ${it.resolvedReturnType.renderReadableWithFqNames()}"
        }.orEmpty()
        return "${name.render()}$params: ${symbol.resolvedReturnType.renderReadableWithFqNames()}"
    }

    private inner class Queries(val fir: FirFile) {
        val symbols = IdentityHashMap<KtSimpleNameExpression, FirBasedSymbol<*>>()
        val expressions = IdentityHashMap<KtExpression, Receiver>()

        init {
            val containers = mutableListOf<FirDeclaration>()
            fir.accept(object : FirVisitorVoid() {
                override fun visitElement(element: FirElement) {
                    val psi = (element.source as? KtPsiSourceElement)?.psi
                    when (element) {
                        is FirResolvedErrorReference -> Unit // Recovery candidates are not successful resolutions.
                        is FirResolvedNamedReference -> if (psi is KtNameReferenceExpression) {
                            symbols.putIfAbsent(psi, element.resolvedSymbol)
                        }
                        is FirResolvedTypeRef -> if (element.coneType !is ConeErrorType) {
                            val node = (psi as? KtTypeReference)?.typeElement ?: psi
                            val userType = (if (node is KtNullableType) node.innerType else node) as? KtUserType
                            val name = userType?.referenceExpression
                            val symbol = element.coneType.toSymbol(output.session)
                            if (name != null && symbol != null) symbols.putIfAbsent(name, symbol)
                        }
                        is FirExpression -> if (psi is KtExpression && element.coneTypeOrNull != null) {
                            val prior = expressions[psi]?.expression
                            if (prior == null || prior.coneTypeOrNull is ConeErrorType || element is FirSmartCastExpression && element.isStable) {
                                expressions[psi] = Receiver(element, containers.toList())
                            }
                            if (element is FirResolvedQualifier && psi is KtNameReferenceExpression) {
                                element.symbol?.let { symbols.putIfAbsent(psi, it) }
                            }
                        }
                    }
                    if (element is FirDeclaration && element !is FirFile) containers.add(element)
                    element.acceptChildren(this)
                    if (element is FirDeclaration && element !is FirFile) containers.removeAt(containers.lastIndex)
                }
            })
        }
    }
}

private data class Receiver(val expression: FirExpression, val containers: List<FirDeclaration>)
private data class MemberSite(val receiver: KtExpression, val range: TextRange, val prefix: String, val safe: Boolean)

private fun SourceText.span(range: TextRange): Span = span(range.startOffset, range.endOffset)

private fun memberSite(expression: KtQualifiedExpression, caret: Int): MemberSite? {
    val operation = expression.node.findChildByType(KtTokens.OPERATIONS) ?: return null
    val receiver = expression.receiverExpressionOrNull ?: return null
    val afterDot = operation.startOffset + operation.textLength
    if (caret < afterDot) return null
    val selector = when (val node = expression.selectorExpression) {
        null -> {
            if (caret != afterDot) return null
            return MemberSite(receiver, TextRange(caret, caret), "", expression is KtSafeQualifiedExpression)
        }
        is KtCallExpression -> node.calleeExpression
        else -> node
    } as? KtNameReferenceExpression ?: return null
    val range = selector.textRange
    if (caret > range.endOffset || caret < range.startOffset && caret != afterDot) return null
    val prefix = selector.text.take((caret - range.startOffset).coerceAtLeast(0)).removePrefix("`").removeSuffix("`")
    return MemberSite(receiver, range, prefix, expression is KtSafeQualifiedExpression)
}
