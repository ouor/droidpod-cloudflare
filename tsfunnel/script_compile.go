package main

import (
	"errors"
	"math/big"
	"reflect"

	"github.com/dop251/goja/ast"
	"github.com/dop251/goja/token"
)

var (
	errLogicalFold = errors.New("Logical expression is too complex to compile.")
	errBigIntFold  = errors.New("BigInt constant expression is too large or complex.")
)

// Goja folds expressions before a VM interrupt or heap watcher can run.
// Bound the actual JS tree, including constants inlined by TypeScript.
type foldBudget struct {
	work int
	bits int
	err  error
}

type foldValue struct {
	constant bool // Goja may fold this expression, including a short-circuit.
	bits     int  // Upper bound for a BigInt result, zero for other values.
}

// Goja has no AST visitor. Walk the syntax fields, starting at Program.Body
// (never File). DeclarationList indexes var bindings already in the body;
// following it again would multiply work in nested functions.
//
// Start each independent expression with one constant() check and one
// emitGetter() pass. Bound repeated evaluations before Goja starts them.
func (b *foldBudget) visit(v reflect.Value, checks, emits int) foldValue {
	if b.err != nil {
		return foldValue{}
	}
	switch v.Kind() {
	case reflect.Interface:
		return b.visit(v.Elem(), checks, emits)
	case reflect.Slice:
		if v.Type() != reflect.TypeFor[[]*ast.VariableDeclaration]() {
			for i := 0; i < v.Len(); i++ {
				b.visit(v.Index(i), 1, 1)
			}
		}
	case reflect.Struct:
		for i := 0; i < v.NumField(); i++ {
			b.visit(v.Field(i), 1, 1)
		}
	case reflect.Pointer:
		if v.IsNil() {
			break
		}
		// At most 12 doublings on one path, plus a script-wide limit.
		b.work += checks + emits
		if emits > 1<<12 || b.work > 1<<18 {
			b.err = errLogicalFold
			break
		}
		switch n := v.Interface().(type) {
		case *ast.BinaryExpression:
			logical := n.Operator == token.LOGICAL_OR || n.Operator == token.LOGICAL_AND || n.Operator == token.COALESCE
			// emitExpr checks its operands again. A logical operator also
			// evaluates its left operand during the constant check itself.
			// Carry both counts through intervening arithmetic operators.
			leftEmits := emits
			if logical {
				leftEmits += checks
			}
			left := b.visit(reflect.ValueOf(n.Left), checks+emits, leftEmits)
			right := b.visit(reflect.ValueOf(n.Right), checks+emits, emits)
			if b.err != nil || !left.constant || (!logical && !right.constant) {
				break
			}
			bits := left.bits + right.bits
			if bits != 0 {
				switch n.Operator {
				case token.EXPONENT, token.SHIFT_LEFT, token.SHIFT_RIGHT:
					bits = b.bigIntSize(n, left.bits, emits)
				}
			}
			return foldValue{constant: true, bits: bits}
		case *ast.UnaryExpression:
			return b.visit(reflect.ValueOf(n.Operand), checks+emits, emits)
		case *ast.NumberLiteral:
			if num, ok := n.Value.(*big.Int); ok {
				return foldValue{constant: true, bits: num.BitLen() + 1}
			}
			return foldValue{constant: true}
		case *ast.BooleanLiteral, *ast.StringLiteral, *ast.NullLiteral:
			return foldValue{constant: true}
		default:
			// Calls, identifiers, etc. cannot be folded. Their children
			// can still contain independently folded expressions.
			b.visit(v.Elem(), 1, 1)
		}
	}
	return foldValue{}
}

// Both operands may be folded. Only a literal count gives a known bound.
// Limit one result to 64 KiB and all powers and shifts to 512 KiB.
func (b *foldBudget) bigIntSize(n *ast.BinaryExpression, bits, emits int) int {
	const maxBits = 8 * (64 << 10)
	const totalBits = 8 * (512 << 10)
	lit, ok := n.Right.(*ast.NumberLiteral)
	if !ok {
		b.err = errBigIntFold
		return 0
	}
	count, ok := lit.Value.(*big.Int)
	if !ok || !count.IsUint64() || count.Uint64() > maxBits {
		b.err = errBigIntFold
		return 0
	}
	size := int(count.Uint64())
	if n.Operator == token.EXPONENT {
		if bits > maxBits/max(1, size) {
			b.err = errBigIntFold
			return 0
		}
		bits *= max(1, size)
	} else {
		bits += size
	}
	if bits > maxBits || bits > (totalBits-b.bits)/emits {
		b.err = errBigIntFold
		return 0
	}
	b.bits += bits * emits
	return bits
}
