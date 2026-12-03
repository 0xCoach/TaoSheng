"""Emit the Room query catalog from Kotlin sources for native SQLite plan tests."""
import json
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[1]
LITERAL = r'(?:"""[\s\S]*?"""|"(?:\\.|[^"\\])*")'
ATOM = LITERAL + r'|\w+'
EXPRESSION = '(?:' + ATOM + r')(?:\s*\+\s*(?:' + ATOM + '))*'


def catalog():
    files = sorted(path for source in ('app/src/main', 'devices/src/commonMain', 'shared/src/commonMain')
                   for path in (ROOT / source).rglob('*.kt'))
    constants = {}
    for path in files:
        for name, literal in re.findall(r'const val (\w+)\s*=\s*(' + LITERAL + ')', path.read_text()):
            constants[name] = literal.strip('"')
    rows = []
    for path in files:
        source = path.read_text()
        matches = list(re.finditer(r'@Query\(\s*(' + EXPRESSION + r')\s*,?\s*\)', source))
        if len(matches) != source.count('@Query('):
            raise ValueError(f'Unrecognized Room query in {path}')
        for match in matches:
            sql = ''.join(atom.strip('"') if atom.startswith('"') else constants[atom]
                          for atom in re.findall(ATOM, match[1]))
            sql = re.sub(r'\$(\w+)', lambda token: constants[token[1]], sql)
            signature = re.search(r'\bfun\s+(\w+)\(([^)]*)\)', source[match.end():])
            key = f'{path.stem}.{signature[1]}'
            rows.append(dict(key=key, path=str(path.relative_to(ROOT)), sql=sql, line=source.count('\n', 0, match.start()) + 1))
    return rows


if __name__ == '__main__':
    print(json.dumps(catalog(), ensure_ascii=False))
