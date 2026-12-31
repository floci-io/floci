#!/usr/bin/env python3
"""Say how far a pull request's shared changes reach, for select-nightly-checks.sh.

Usage: nightly_change_scope.py <base commit>, from the root of the checkout that holds the change.

Reads the files that every container service shares, at <base commit> and as checked out, and prints one line per
selection, with its reason on stderr:
  service <svc>   the change reaches services/<svc>/ as a change to its own package would
  images <svc>    the change reaches an image services/<svc>/ runs: as service, and its own checks of every group
  dns             the change reaches the DNS server
  containers      every docker-e2e check
  group <group>   every check of that group
  everything      every nightly check

- An image setting (a key, accessor or constant with the word "image" in it) of application.yml or EmulatorConfig
  reaches the service that owns it and the services whose source reads it. Comments, and names that only start with
  the word (imagebuilder), are not settings. One outside floci.services, or read outside services/, reaches every
  container.
- A core/common/docker class reaches the services that name it, directly or through other classes of that package.
  One that is wired without being named (CDI events, producers, reflection), that nothing names or that other shared
  code names reaches every container.
- A change to the group patterns and timeouts of select-nightly-checks.sh reaches the groups whose timeout it changes
  or that gain or lose a check that exists at both commits. Any other change to that script, this one or
  nightly-checks.yml that is more than comments reaches everything.
Whatever this cannot place reaches every container.
"""
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

MAIN = 'src/main/java/io/floci/aws/'
DOCKER = MAIN + 'core/common/docker/'
CONFIG = MAIN + 'config/'
MAPPING = CONFIG + 'EmulatorConfig.java'
YAML = ('src/main/resources/application.yml', 'src/test/resources/application.yml')
WORKFLOW = '.github/workflows/nightly-checks.yml'
SELECTOR = '.github/ci/select-nightly-checks.sh'
ANALYZER = '.github/ci/nightly_change_scope.py'
TESTS = 'src/test/java/'

# The interfaces of EmulatorConfig with one accessor per service.
PER_SERVICE = ('ServicesConfig', 'ServiceStorageOverrides')
WIRED = re.compile(r'@(?:Observes|ObservesAsync|Produces|Startup|Scheduled|RegisterForReflection|TargetClass)\b')
STRING_LITERAL = r'"(?:\\.|[^"\\\n])*"'
STRING = re.compile(STRING_LITERAL)
JAVA_TOKEN = re.compile(r'"""[\s\S]*?"""|' + STRING_LITERAL + r'|\'(?:\\.|[^\'\\\n])+\'|/\*[\s\S]*?\*/|//[^\n]*')
# The parts of the selector that say which checks a group has and how long it may take.
GROUP_DATA = re.compile(r"^(?:RUNNER|APPS)='[^']*'$|(?<=:)\d+(?=[ ;])", re.M)


def git(*args):
    return subprocess.run(['git', *args], check=True, capture_output=True, text=True).stdout


def at_base(base, path):
    """The file's text at the base commit, or None when it is not there."""
    shown = subprocess.run(['git', 'show', f'{base}:{path}'], capture_output=True, text=True, errors='replace')
    return shown.stdout if shown.returncode == 0 else None


def checked_out(path):
    return Path(path).read_text(encoding='utf-8', errors='replace') if Path(path).is_file() else None


def without_comments(java):
    return JAVA_TOKEN.sub(lambda m: ' ' if m.group().startswith('/') else m.group(), java)


def code(text):
    """A script's or workflow's lines without the blank ones and the ones that are only a comment."""
    return '\n'.join(line for line in (text or '').splitlines() if line.strip() and not line.lstrip().startswith('#'))


def names_image(text):
    words = re.findall(r'[A-Z]+(?![a-z])|[A-Z]?[a-z]+', text)
    return any(word.lower() in ('image', 'images') for word in words)


def camel(key):
    head, *tail = key.split('-')
    return head + ''.join(part.capitalize() for part in tail)


def yaml_settings(text):
    """{key path: value} of a YAML file of nested maps, list items joined into their key's value."""
    settings, stack = {}, []
    for line in (text or '').splitlines():
        line = re.sub(r'(^|\s)#.*$', '', line).rstrip()
        if not line.strip():
            continue
        indent = len(line) - len(line.lstrip())
        entry = re.match(r'\s*("[^"]+"|[\w.%-]+):(?:\s+(.*))?$', line)
        if entry is None:
            path = tuple(key for _, key in stack)
            settings[path] = settings.get(path, '') + '\n' + line.strip()
            continue
        while stack and stack[-1][0] >= indent:
            stack.pop()
        stack.append((indent, entry.group(1).strip('"')))
        settings[tuple(key for _, key in stack)] = entry.group(2) or ''
    return settings


def mapping_members(java):
    """({(interface, member): declaration}, {interface: header}) of a config mapping's source."""
    members, headers, stack = {}, {}, []
    text, body = '', 0
    # A string is one token, so its braces and semicolons are not the declaration's.
    for token in re.findall(STRING_LITERAL + r'|[{};]|[^"{};]+', without_comments(java or '')):
        nested = re.search(r'\b(?:interface|enum|class|record)\s+(\w+)([^{]*)$', text)
        if token == '{' and body == 0 and nested:
            stack.append(nested.group(1))
            headers[nested.group(1)] = nested.group(2)
            text = ''
            continue
        if token == '}' and body == 0:
            if stack:
                stack.pop()
            text = ''
            continue
        text += token
        body += (token == '{') - (token == '}')
        if body == 0 and token in ('}', ';') and stack:
            declaration = ' '.join(text.split())
            plain = STRING.sub('""', declaration)
            name = re.search(r'(\w+)\s*\([^()]*\)\s*(?:[;{]|throws\b)', plain) or re.search(r'(\w+)\s*(?:=|;)', plain)
            key = (stack[-1], name.group(1) if name else declaration)
            members[key] = members.get(key, '') + declaration
            text = ''
    return members, headers


def mapping_owners(java, interface):
    """The accessors of the services whose settings the interface holds, or None when others hold it too."""
    members, headers = mapping_members(java)
    links = {name: set(re.findall(r'\w+', header)) & headers.keys() for name, header in headers.items()}
    accessors = []
    for (holder, member), declaration in members.items():
        types = set(re.findall(r'\w+', STRING.sub('', declaration))) & headers.keys()
        if holder in PER_SERVICE:
            accessors.append((member, types))
        else:
            links[holder] |= types

    def reached(start):
        seen, todo = set(), list(start)
        while todo:
            name = todo.pop()
            if name not in seen:
                seen.add(name)
                todo.extend(links[name])
        return seen

    if interface in reached({'EmulatorConfig'} & headers.keys()):
        return None
    return {member for member, types in accessors if interface in reached(types)} or None


class Scope:
    def __init__(self, base):
        self.base = base
        self.lines = {}
        self.sources = None

    def add(self, line, reason):
        if line not in self.lines:
            self.lines[line] = reason
            print(f'{line}: {reason}', file=sys.stderr)

    def main_sources(self):
        """{path under src/main/java/io/floci/aws: source without comments}."""
        if self.sources is None:
            self.sources = {str(path.relative_to(MAIN)): without_comments(checked_out(path))
                            for path in sorted(Path(MAIN).rglob('*.java'))}
        return self.sources

    def image_setting(self, accessor, member, reason):
        """An image setting of the service whose accessor is given: its package and whatever else reads it."""
        service = accessor.replace('-', '').lower()
        if not Path(MAIN, 'services', service).is_dir():
            self.add('containers', f'{reason}, which has no services/{service} package')
            return
        self.add(f'images {service}', reason)
        reads = [re.compile(rf'\.\s*{re.escape(camel(name))}\(\)') for name in (accessor, member)]
        for path, source in self.main_sources().items():
            if not path.startswith(('config/', f'services/{service}/')) and all(r.search(source) for r in reads):
                if path.startswith('services/'):
                    self.add(f'images {path.split("/")[1]}', f'{path} reads {reason}')
                else:
                    self.add('containers', f'{path} reads {reason}')

    def yaml(self, path):
        old, new = yaml_settings(at_base(self.base, path)), yaml_settings(checked_out(path))
        for key in sorted(old.keys() | new.keys()):
            if old.get(key) == new.get(key) or not any(names_image(part) for part in (*key, new.get(key) or '')):
                continue
            reason = f'{".".join(key)} in {path}'
            owner = re.match(r'floci\.(?:storage\.)?services\.([^.]+)\.', '.'.join(key))
            if owner:
                self.image_setting(owner.group(1), key[-1], reason)
            else:
                self.add('containers', reason)

    def mapping(self):
        old, new = at_base(self.base, MAPPING), checked_out(MAPPING)
        before, after = mapping_members(old)[0], mapping_members(new)[0]
        for key in sorted(before.keys() | after.keys()):
            interface, member = key
            changed = [text for text in (before.get(key), after.get(key)) if text]
            if before.get(key) == after.get(key) or not (
                    names_image(member) or any(names_image(s) for text in changed for s in STRING.findall(text))):
                continue
            reason = f'{interface}.{member} in EmulatorConfig'
            owners = mapping_owners(new if key in after else old, interface)
            if owners is None:
                self.add('containers', reason)
            for owner in sorted(owners or ()):
                self.image_setting(owner, member, reason)

    def config(self, path):
        old, new = (set(without_comments(text or '').splitlines())
                    for text in (at_base(self.base, path), checked_out(path)))
        if any(names_image(line) for line in old ^ new):
            self.add('containers', f'an image in {path}')

    def docker(self, path):
        sources = self.main_sources()
        folder = DOCKER.removeprefix(MAIN)
        classes = {name.removeprefix(folder).removesuffix('.java'): name for name in sources
                   if re.fullmatch(re.escape(folder) + r'\w+\.java', name)}
        changed = path.removeprefix(DOCKER).removesuffix('.java')
        if changed not in classes:
            self.add('containers', f'{path} is not a class of the checkout')
            return
        words = {name: set(re.findall(r'\w+', source)) for name, source in sources.items()}
        reached, todo = set(), [changed]
        while todo:
            name = todo.pop()
            if name in reached:
                continue
            reached.add(name)
            source = sources[classes[name]]
            if WIRED.search(source):
                self.add('containers', f'{changed} reaches {name}, which is wired without being named')
                return
            # A type is used through the supertypes of its own package too.
            header = re.search(rf'\b(?:class|interface|record|enum)\s+{name}\b([^{{]*)\{{', source)
            todo += set(re.findall(r'\w+', header.group(1) if header else '')) & classes.keys()
            todo += [other for other, file in classes.items() if name in words[file]]
        users = [name for name in sources if not name.startswith(folder) and words[name] & reached]
        shared = [name for name in users if not name.startswith(('services/', 'core/common/dns/'))]
        if shared or not users:
            self.add('containers', f'{changed} is used by {shared[0] if shared else "no class that names it"}')
            return
        for name in users:
            self.add('dns' if name.startswith('core/') else f'service {name.split("/")[1]}',
                     f'{name} uses {changed} or a class built on it')

    def workflow(self):
        # A uses: line ends in the comment that names its version; elsewhere a # may be part of a script.
        old, new = (re.sub(r'(?m)^(\s*(?:- )?uses: \S+)\s+#.*$', r'\1', code(text))
                    for text in (at_base(self.base, WORKFLOW), checked_out(WORKFLOW)))
        if old != new:
            self.add('everything', f'{WORKFLOW} changed')

    def selector(self):
        old_script = at_base(self.base, SELECTOR)
        if old_script is None:
            self.add('everything', f'{SELECTOR} is new')
            return
        if GROUP_DATA.sub('', code(old_script)) != GROUP_DATA.sub('', code(checked_out(SELECTOR))):
            self.add('everything', f'the rules of {SELECTOR} changed')
            return
        checks = [name for name in git('ls-tree', '-r', '--name-only', self.base, '--', TESTS).splitlines()
                  if name.endswith('NightlyIntegrationTest.java') and Path(name).is_file()]
        try:
            old, new = scheduled(old_script, checks), scheduled(checked_out(SELECTOR), checks)
        except (subprocess.CalledProcessError, ValueError, KeyError) as error:
            self.add('everything', f'the groups before and after cannot be compared: {error}')
            return
        for group in sorted(new.keys() - {g for g in old if old[g] == new.get(g)}):
            self.add(f'group {group}', f'its timeout or checks changed in {SELECTOR}')


def scheduled(script, checks):
    """{group: (timeouts, checks)} of a scheduled run of the selector over the given checks."""
    with tempfile.TemporaryDirectory() as directory:
        for name in checks:
            file = Path(directory, name)
            file.parent.mkdir(parents=True, exist_ok=True)
            file.touch()
        env = {key: value for key, value in os.environ.items()
               if key not in ('BASE', 'PR', 'SELECT_NIGHTLY_FILES', 'GITHUB_OUTPUT')}
        run = subprocess.run(['bash', '-c', script], cwd=directory, env=env, check=True, capture_output=True, text=True)
    groups = {}
    for entry in json.loads(run.stdout):
        timeouts, classes = groups.setdefault(entry['group'], (set(), set()))
        timeouts.add(entry['timeout'])
        classes.update(entry['classes'].split())
    return groups


def main():
    if len(sys.argv) != 2:
        sys.exit('usage: nightly_change_scope.py <base commit>')
    scope = Scope(sys.argv[1])
    for path in git('diff', '--no-renames', '--name-only', sys.argv[1], 'HEAD').splitlines():
        if path in YAML:
            scope.yaml(path)
        elif path == MAPPING:
            scope.mapping()
        elif path.startswith(CONFIG):
            scope.config(path)
        elif path.startswith(DOCKER):
            scope.docker(path)
        elif path == WORKFLOW:
            scope.workflow()
        elif path == SELECTOR:
            scope.selector()
        elif path == ANALYZER:
            scope.add('everything', f'{ANALYZER} changed')
    print('\n'.join(scope.lines))


if __name__ == '__main__':
    main()
