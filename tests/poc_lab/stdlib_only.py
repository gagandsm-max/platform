#!/usr/bin/env python3
"""Audit static imports of host controller modules and their local dependencies.

This utility never imports or executes the modules it inspects. Docker/Git/gh
executables are separate system prerequisites; no Python package is installed.
"""
import ast
from pathlib import Path
import sys

ENTRIES=('guard','runtime','readiness')
DYNAMIC={'__import__','import_module','exec','eval','spec_from_file_location','exec_module','load_module'}


def audit(root,entries=ENTRIES,extra_roots=()):
    roots=tuple(Path(p).resolve() for p in (root,*extra_roots))
    pending=list(entries);seen=set()
    while pending:
        module=pending.pop()
        if module in seen:continue
        choices=[p/(module+'.py') for p in roots if (p/(module+'.py')).exists() or (p/(module+'.py')).is_symlink()]
        if len(choices)!=1:raise ValueError('missing or ambiguous local controller dependency')
        path=choices[0]
        if path.is_symlink() or path.resolve().parent not in roots or not path.is_file():
            raise ValueError('controller dependency leaves its local source directory')
        tree=ast.parse(path.read_text(),filename=path.name)
        seen.add(module)
        for node in ast.walk(tree):
            if isinstance(node,ast.Call):
                called=node.func.id if isinstance(node.func,ast.Name) else node.func.attr if isinstance(node.func,ast.Attribute) else None
                if called in DYNAMIC:raise ValueError('dynamic loading/execution needs explicit source review')
            if isinstance(node,ast.Import):names=[alias.name for alias in node.names]
            elif isinstance(node,ast.ImportFrom):
                if node.level or node.module is None:raise ValueError('relative imports are not admitted in standalone controller scripts')
                names=[node.module]
            else:continue
            for name in names:
                first=name.split('.')[0]
                if any((p/(first+'.py')).exists() or (p/(first+'.py')).is_symlink() for p in roots):pending.append(first)
                elif first not in sys.stdlib_module_names:
                    raise ValueError('non-stdlib controller import: '+first)
    return sorted(seen)


if __name__=='__main__':
    root=Path(__file__).parent
    if sys.argv[1:]==['--host-runner']:
        modules=audit(root,('run_a','host_controller','runtime','readiness','guard'),(root.parent/'poc_lab_a',))
    elif not sys.argv[1:]:modules=audit(root)
    else:raise SystemExit('usage: stdlib_only.py [--host-runner]')
    print('Controller static import graph uses only stdlib/local audited modules: '+', '.join(modules))
