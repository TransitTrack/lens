#!/usr/bin/env python3
"""Check the local integrity of the OpenAPI documents: references, path parameters, operation ids."""
from pathlib import Path
import re
import sys

import yaml

root = Path(__file__).resolve().parent.parent

def resolve(api, ref):
    """The object a local reference points to, or None."""
    target = api
    for part in ref[2:].split('/'):
        part = part.replace('~1', '/').replace('~0', '~')
        if not isinstance(target, dict) or part not in target:
            return None
        target = target[part]
    return target


def refs(value):
    if isinstance(value, dict):
        ref = value.get('$ref')
        if ref and ref.startswith('#/'):
            yield ref
        for child in value.values():
            yield from refs(child)
    elif isinstance(value, list):
        for child in value:
            yield from refs(child)


def check(contract):
    api = yaml.safe_load(contract.read_text())
    errors = []
    operations = []
    canonical_paths = {}
    for path, path_item in api.get('paths', {}).items():
        canonical = re.sub(r'\{[^{}]+\}', '{}', path)
        if canonical in canonical_paths:
            errors.append(f'Equivalent templated paths: {path} and {canonical_paths[canonical]}')
        canonical_paths[canonical] = path
        for method, op in path_item.items():
            if method not in {'get', 'post', 'put', 'patch', 'delete', 'options', 'head', 'trace'}:
                continue
            operations.append(op)
            expected = set(re.findall(r'\{([^{}]+)\}', path))
            parameters = [(resolve(api, p['$ref']) or {}) if '$ref' in p else p for p in op.get('parameters', [])]
            path_params = [p for p in parameters if p.get('in') == 'path']
            if expected != {p['name'] for p in path_params} or any(not p.get('required') for p in path_params):
                errors.append(f'Invalid path parameters: {method.upper()} {path}')
            params = [(p.get('in'), p.get('name')) for p in parameters]
            if len(params) != len(set(params)):
                errors.append(f'Duplicate parameters: {method.upper()} {path}')
            if not op.get('responses'):
                errors.append(f'Missing responses: {method.upper()} {path}')
    ids = [op.get('operationId') for op in operations]
    if None in ids or len(ids) != len(set(ids)):
        errors.append('Missing or duplicate operationId')
    errors += [f'Unresolved reference: {ref}' for ref in refs(api) if resolve(api, ref) is None]
    schemas = api.get('components', {}).get('schemas', {})
    if not errors:
        print(f"OK: {contract.name}: {len(operations)} operations, {len(api['paths'])} paths, {len(schemas)} schemas; references checked")
    return [f'{contract.name}: {error}' for error in errors]


errors = [error for contract in sorted((root / 'api-contract').glob('*openapi.yaml')) for error in check(contract)]
if errors:
    print('\n'.join(errors), file=sys.stderr)
    sys.exit(1)
