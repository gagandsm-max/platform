package main

import (
	"go/ast"
	"go/parser"
	"go/token"
	"testing"
)

// Control liveness is an actual mTLS request, not a synthetic telemetry record.
func TestProductionReconcileLoopWiresControlHeartbeat(t *testing.T) {
	file, err := parser.ParseFile(token.NewFileSet(), "main.go", nil, 0)
	if err != nil {
		t.Fatal(err)
	}
	found := false
	ast.Inspect(file, func(n ast.Node) bool {
		call, ok := n.(*ast.CallExpr)
		if !ok {
			return true
		}
		name, ok := call.Fun.(*ast.Ident)
		if !ok || name.Name != "runControlReconcileLoop" || len(call.Args) < 7 {
			return true
		}
		for _, arg := range call.Args[6:] {
			factory, ok := arg.(*ast.CallExpr)
			if !ok {
				continue
			}
			fn, ok := factory.Fun.(*ast.Ident)
			if ok && fn.Name == "heartbeatIteration" {
				found = true
			}
		}
		return true
	})
	if !found {
		t.Fatal("production control reconcile loop has no real liveness heartbeat hook")
	}
}
