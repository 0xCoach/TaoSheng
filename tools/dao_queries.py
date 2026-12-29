"""Emit the Room query catalog from Kotlin sources for native SQLite plan tests."""
import json
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[1]
LITERAL = r'(?:"""[\s\S]*?"""|"(?:\\.|[^"\\])*")'
ATOM = LITERAL + r'|\w+(?:\.\w+)*'
EXPRESSION = '(?:' + ATOM + r')(?:\s*\+\s*(?:' + ATOM + '))*'
REFERENCE = re.compile(r'\$(?:\{([\w.]+)\}|(\w+))')


def catalog():
    files = sorted(path for source in ('app/src/main', 'devices/src/commonMain', 'shared/src/commonMain')
                   for path in (ROOT / source).rglob('*.kt'))
    constants = {}
    for path in files:
        source = path.read_text()
        package = re.search(r'^package\s+([\w.]+)', source, re.M)
        # Kotlin 允许使用包名引用顶层常量，也会在编译时展开整数插值。
        for name, value in re.findall(r'const val (\w+)\s*=\s*(' + LITERAL + r'|-?\d[\d_]*L?\b)', source):
            literal = value.strip('"') if value.startswith('"') else str(int(value.rstrip('L')))
            constants[name] = constants[f'{path.stem}.{name}'] = literal
            if package:
                constants[f'{package[1]}.{name}'] = literal

    def expand(sql, stack=()):
        def replace(match):
            name = match[1] or match[2]
            key = name if name in constants else '.'.join(name.split('.')[-2:])
            if key in stack or key not in constants:
                raise ValueError(f'Unresolved Room constant: {stack} -> {name}')
            return expand(constants[key], stack + (key,))
        return REFERENCE.sub(replace, sql)
    rows = []
    for path in files:
        source = path.read_text()
        matches = list(re.finditer(r'@Query\(\s*(' + EXPRESSION + r')\s*,?\s*\)', source))
        if len(matches) != source.count('@Query('):
            raise ValueError(f'Unrecognized Room query in {path}')
        for match in matches:
            sql = ''.join(atom.strip('"') if atom.startswith('"') else constants[atom]
                          for atom in re.findall(ATOM, match[1]))
            sql = expand(sql)
            if '$' in sql:
                raise ValueError(f'Unexpanded Room query in {path}: {sql}')
            signature = re.search(r'\bfun\s+(\w+)\(([^)]*)\)', source[match.end():])
            key = f'{path.stem}.{signature[1]}'
            rows.append(dict(key=key, path=str(path.relative_to(ROOT)), sql=sql, line=source.count('\n', 0, match.start()) + 1))
    return rows


if __name__ == '__main__':
    print(json.dumps(catalog(), ensure_ascii=False))
