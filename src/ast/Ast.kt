package lang.ast

import lang.diag.Span

interface Node {
    val span: Span
}

interface Decl : Node {
    val name: String
}

abstract class Expr : Node {
    var type: SemaType = SemaType.Unit
}
