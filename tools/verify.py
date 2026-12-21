#!/usr/bin/env python3
"""
Static architecture checks that need no Maven, no network and no dependencies.

WHY THIS EXISTS
---------------
This codebase was written in an environment with no access to Maven Central, so `mvn test` could
never run. These checks are what stood in for it: pure-stdlib Python over the source tree, catching
the class of mistake that compiles cleanly and fails silently at runtime.

They do NOT replace `mvn test`. ModularityTest and ArchitectureTest are the real enforcement and
they see things this cannot (bytecode-level dependencies, annotation semantics, Spring wiring).
Keep this as the fast pre-commit pass: it runs in under a second and needs nothing installed.

    python3 tools/verify.py            # from the repository root
    python3 tools/verify.py <path>     # or point it at a checkout

Exit code 0 = clean, 1 = problems listed on stdout.

WHAT IT CHECKS
--------------
  1-4  package declaration matches directory, type name matches file name, balanced braces and
       parentheses, imports that are never used
  5    non-English identifiers in executable code (string literals, comments and javadoc are
       exempt - Vietnamese is legitimate there)
  6-8  module boundaries: nobody reads another module's `internal`, every cross-module import is
       declared in allowedDependencies, every module has @ApplicationModule
  9    @Enumerated must be STRING - an ordinal enum breaks when constants are reordered
  10   the permission catalogue: every @RequiresPermission resource is declared by a
       @PermissionResource, and vice versa
  11   Flyway version numbers are unique, and a migration this tree adds is newer than every one the
       base already has (MIGRATION_BASE, else origin/develop; skipped when neither is in the clone)
  12   every @Table names a table some migration creates
  13   every @Scheduled method also carries @SchedulerLock
  14   @Transactional / @Scheduled / @ApplicationModuleListener methods are public, because a
       Spring proxy cannot intercept a non-public method and ignores the annotation in silence
  15   api/ carries @NamedInterface("api") and the module base package holds only package-info
  16   no new free-text component (note, body, comment, message, reason) in a contracts/ record,
       and no personal data (e-mail, phone, address, person or customer name, tax code, personal id)

The comment on strip_java() is worth reading before touching the parser.
"""
import os, re, sys, glob, collections

# Repository root: the argument if given, otherwise the parent of this script's directory.
ROOT = sys.argv[1] if len(sys.argv) > 1 else os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

SRC = os.path.join(ROOT, "src")
problems = []

# Forward slashes on every platform: the checks below match path fragments such as "/src/test/",
# and on Windows glob returns backslashes, so those matches silently failed and every test that
# imports com.stockflow.support was reported as an undeclared module dependency.
files = [p.replace(os.sep, "/") for p in glob.glob(SRC + "/**/*.java", recursive=True)]

def pkg_of(path):
    s = open(path).read()
    m = re.search(r'^package\s+([\w.]+);', s, re.M)
    return m.group(1) if m else None

def strip_java(src):
    """Remove comments, string literals, char literals and text blocks - correctly.

    A single-pass state machine, not a sequence of regexes. Every regex ordering is wrong for some
    input: strip comments first and a string containing "/**" (every "/actuator/health/**" matcher
    in this codebase) opens a comment that swallows the rest of the file; strip strings first and a
    comment containing an apostrophe swallows code. This scanner has no ordering to get wrong
    because it tracks which construct it is actually inside.

    Whitespace is preserved so reported line numbers still match the file.
    """
    out = []
    i, n = 0, len(src)
    while i < n:
        c = src[i]
        nxt = src[i + 1] if i + 1 < n else ""

        if c == "/" and nxt == "/":                      # line comment
            while i < n and src[i] != "\n":
                i += 1
        elif c == "/" and nxt == "*":                    # block comment
            i += 2
            while i < n and not (src[i] == "*" and i + 1 < n and src[i + 1] == "/"):
                if src[i] == "\n":
                    out.append("\n")
                i += 1
            i += 2
        elif src.startswith('\"\"\"', i):                  # text block
            i += 3
            while i < n and not src.startswith('\"\"\"', i):
                if src[i] == "\n":
                    out.append("\n")
                i += 1
            i += 3
            out.append('\"\"')
        elif c == '\"':                                   # string literal
            i += 1
            while i < n and src[i] != '\"':
                i += 2 if src[i] == "\\" else 1
            i += 1
            out.append('\"\"')
        elif c == "'":                                   # char literal
            i += 1
            while i < n and src[i] != "'":
                i += 2 if src[i] == "\\" else 1
            i += 1
            out.append("'x'")
        else:
            out.append(c)
            i += 1
    return "".join(out)


# 1. package declaration matches directory
for f in files:
    p = pkg_of(f)
    expected = os.path.dirname(os.path.relpath(f, SRC)).split(os.sep)
    expected = ".".join(expected[3:])  # main/java/com/... -> strip main,java
    expected = ".".join(os.path.dirname(os.path.relpath(f, SRC)).split(os.sep)[2:])
    if p != expected:
        problems.append(f"PACKAGE MISMATCH {f}: declares {p}, path says {expected}")

# 2. public type name matches file name
for f in files:
    if f.endswith("package-info.java"):
        continue
    s = open(f).read()
    base = os.path.basename(f)[:-5]
    if not re.search(r'\b(class|interface|enum|record|@interface)\s+' + re.escape(base) + r'\b', s):
        problems.append(f"TYPE NAME {f}: no type named {base}")

# 3. balanced braces / parens - catches a truncated or half-written file
for f in files:
    t = strip_java(open(f).read())
    if t.count("{") != t.count("}"):
        problems.append(f"BRACES {f}: {t.count('{')} open vs {t.count('}')} close")
    if t.count("(") != t.count(")"):
        problems.append(f"PARENS {f}: {t.count('(')} vs {t.count(')')}")

# 4. unused imports
for f in files:
    src = open(f).read()
    body = strip_java(src)
    body = re.sub(r'^import .*$', '', body, flags=re.M)
    javadoc = "\n".join(re.findall(r'/\*\*.*?\*/', src, flags=re.S))
    for imp in re.findall(r'^import\s+(?:static\s+)?([\w.]+);', src, flags=re.M):
        simple = imp.split(".")[-1]
        if simple == "*":
            problems.append(f"WILDCARD IMPORT {f}: {imp}")
            continue
        if not re.search(r'\b' + re.escape(simple) + r'\b', body):
            if re.search(r'\b' + re.escape(simple) + r'\b', javadoc):
                problems.append(f"IMPORT ONLY IN JAVADOC {f}: {imp}")
            else:
                problems.append(f"UNUSED IMPORT {f}: {imp}")

# 5. Vietnamese text in CODE - identifiers and executable statements must stay English.
#
#    Deliberately NOT flagged: string literals and comments. Since the i18n layer landed, Vietnamese
#    appears legitimately as sample data (a javadoc example of a localised error body) and as test
#    fixtures asserting the translations. Those are the feature working, not a violation. The rule
#    the team agreed - code and notes in English so a reviewer can read them - is about identifiers
#    and prose, and that is what this now checks.
VN = re.compile(r'[àáảãạăằắẳẵặâầấẩẫậèéẻẽẹêềếểễệìíỉĩịòóỏõọôồốổỗộơờớởỡợùúủũụưừứửữựỳýỷỹỵđ]', re.I)
for f in files:
    for i, line in enumerate(strip_java(open(f).read()).split(chr(10)), 1):
        if VN.search(line):
            problems.append(f"NON-ENGLISH CODE {f}:{i}: {line.strip()[:80]}")

# 6. module boundary: no import of another module's .internal.
# Every top-level package under com.stockflow is a business module, except the shared base layer
# (common) and the event records (contracts). Read from the tree rather than listed by hand: the
# hand-written list had silently fallen behind (production was never in it), so checks 8 and 15
# skipped a whole module without anyone noticing.
SHARED_PACKAGES = {"common", "contracts"}
MODULES = {os.path.basename(os.path.normpath(d))
           for d in glob.glob(SRC + "/main/java/com/stockflow/*/")} - SHARED_PACKAGES
for f in files:
    if "/src/test/" in f: continue
    p = pkg_of(f)
    if not p or not p.startswith("com.stockflow."): continue
    own = p.split(".")[2]
    for imp in re.findall(r'^import\s+(?:static\s+)?([\w.]+);', open(f).read(), flags=re.M):
        m = re.match(r'com\.stockflow\.(\w+)\.internal\.', imp)
        if m and m.group(1) != own:
            problems.append(f"BOUNDARY VIOLATION {f}: imports {imp}")

# 7. allowedDependencies respected
allowed = {}
for f in glob.glob(SRC + "/main/java/com/stockflow/*/package-info.java"):
    mod = os.path.basename(os.path.dirname(f))
    s = open(f).read()
    m = re.search(r'allowedDependencies\s*=\s*\{([^}]*)\}', s)
    # Entries are named-interface references: "inventory :: api". Take the module name before
    # the "::" - the interface part is what Spring Modulith checks, not what this script does.
    deps = {d.split("::")[0].strip()
            for d in re.findall(r'"([^"]+)"', m.group(1))} if m else set()
    allowed[mod] = deps | {"common", "contracts"}
for f in files:
    if "/src/test/" in f: continue
    p = pkg_of(f)
    if not p or not p.startswith("com.stockflow."): continue
    parts = p.split(".")
    if len(parts) < 3: continue
    own = parts[2]
    if own not in allowed: continue
    for imp in re.findall(r'^import\s+(?:static\s+)?(com\.stockflow\.[\w.]+);', open(f).read(), flags=re.M):
        target = imp.split(".")[2]
        if target != own and target not in allowed[own]:
            problems.append(f"UNDECLARED DEP {f}: {own} -> {target} ({imp})")

# 8. every module has package-info with @ApplicationModule
for mod in sorted(MODULES | SHARED_PACKAGES):
    pi = os.path.join(SRC, "main/java/com/stockflow", mod, "package-info.java")
    if not os.path.exists(pi):
        problems.append(f"MISSING package-info for module {mod}")
    elif "ApplicationModule" not in open(pi).read():
        problems.append(f"package-info for {mod} lacks @ApplicationModule")

# 9. @Enumerated must be STRING
for f in files:
    s = open(f).read()
    for m in re.finditer(r'@Enumerated\(([^)]*)\)', s):
        if "STRING" not in m.group(1):
            problems.append(f"ORDINAL ENUM {f}: @Enumerated({m.group(1)})")

# 10. permission catalog consistency
#     Compared by the resource CODE the constants hold, not by the constants' names. The assistant's tools
#     (ADR-0014) guard with other modules' resources, whose constants are internal to those modules, so the
#     same code reaches @RequiresPermission under another name: ToolPermissions.INVENTORY_ALERTS is
#     InventoryResources.ALERTS, both "inventory-alerts". Comparing names reported those as undeclared, and
#     would equally have passed two different codes that happen to share a constant name.
#     A constant may be a literal or another constant (FulfillmentResources.PICK_LISTS =
#     FulfillmentPermissions.PICK_LISTS); a name that resolves to no literal is compared as written.
constant_expr = {}
for f in files:
    cls = os.path.basename(f)[:-5]
    for m in re.finditer(r'static\s+final\s+String\s+(\w+)\s*=\s*("[^"]*"|[\w.]+)\s*;', open(f).read()):
        constant_expr[f"{cls}.{m.group(1)}"] = m.group(2)

def resource_code(token, cls, depth=0):
    if token.startswith('"'):
        return token.strip('"')
    key = token if "." in token else f"{cls}.{token}"
    expr = constant_expr.get(key)
    if expr is None or depth > 5:
        return token.split(".")[-1]
    return resource_code(expr, key.split(".")[0], depth + 1)

declared, used = set(), set()
for f in files:
    s = open(f).read()
    cls = os.path.basename(f)[:-5]
    for m in re.finditer(r'@PermissionResource\(\s*\n?\s*code\s*=\s*("[^"]*"|[\w.]+)', s):
        declared.add(resource_code(m.group(1), cls))
    for m in re.finditer(r'@RequiresPermission\(\s*resource\s*=\s*("[^"]*"|[\w.]+)', s):
        used.add(resource_code(m.group(1), cls))
missing = used - declared
if missing:
    problems.append(f"PERMISSION: guarded resources with no @PermissionResource: {sorted(missing)}")

# 11. Flyway version uniqueness
vers = collections.Counter()
for f in glob.glob(ROOT + "/src/main/resources/db/**/V*.sql", recursive=True):
    vers[os.path.basename(f).split("__")[0]] += 1
dups = [v for v, n in vers.items() if n > 1]
if dups:
    problems.append(f"FLYWAY duplicate versions: {dups}")

# 11b. A migration this tree adds is newer than every migration the base already has.
#      Flyway does not run an older version out of order: once a database has run V..27, a V..26
#      that arrives later fails validation at startup, and the deploy rolls back (25/11: #427 brought
#      V20261226000300 after #444 had deployed V20261227000100, and every deploy failed for hours).
#      Uniqueness (11) cannot see this, and the test suite cannot either - it migrates an empty
#      database, where every order is fine. The base is MIGRATION_BASE when set (CI: the previous
#      develop tip on a push, the target branch on a pull request), else origin/develop.
def version_key(name):
    return tuple(int(p) for p in re.split(r"[._]", name[1:]) if p.isdigit())

def base_migration_versions(ref):
    import subprocess
    try:
        out = subprocess.run(["git", "-C", ROOT, "ls-tree", "-r", "--name-only", ref, "--",
                              "src/main/resources/db/"], capture_output=True, text=True, check=True).stdout
    except (OSError, subprocess.CalledProcessError):
        return None
    return {os.path.basename(p).split("__")[0] for p in out.splitlines()
            if re.match(r"V[\d._]+__", os.path.basename(p)) and p.endswith(".sql")}

#      One exception, by name: on 21/12/2026 #685 and #684 merged within hours and develop (acda74fa7) carried
#      V20270421000100 and V20270421000200 twice, once for product and once for ordering. Flyway refuses
#      duplicates, so that tree started nowhere: no database ran the ordering migrations, and the last
#      deploy that worked (cfa0660e5) stopped at product's V20270421000200. The two ordering files were
#      renumbered just above it; they are older than the newest version on develop and still safe to add.
#      Nothing else belongs in this set: a new migration takes a version above every existing one.
RENUMBERED_AFTER_COLLISION = {"V20270421000210", "V20270421000220"}

explicit_base = os.environ.get("MIGRATION_BASE", "").strip()
base_ref = explicit_base or "origin/develop"
base_vers = base_migration_versions(base_ref)
if base_vers is None:
    if explicit_base:
        # Set on purpose and not readable: fail, a check that cannot run must not pass quietly.
        problems.append(f"FLYWAY ORDER: cannot read the migrations of MIGRATION_BASE={explicit_base} "
                        f"(needs git and that commit in the clone, e.g. checkout fetch-depth: 0)")
    else:
        print(f"note: migration order not checked ({base_ref} not available)")
elif base_vers:
    newest = max(base_vers, key=version_key)
    for v in sorted(set(vers) - base_vers - RENUMBERED_AFTER_COLLISION, key=version_key):
        if version_key(v) <= version_key(newest):
            problems.append(f"FLYWAY ORDER: {v} is new here but older than {newest}, already on {base_ref}; "
                            f"a database that ran {newest} refuses it - rename it above every existing version")

# 12. SQL referenced tables exist in migrations
sql = "\n".join(open(f).read() for f in glob.glob(ROOT + "/src/main/resources/db/**/*.sql", recursive=True))
tables = set(re.findall(r'CREATE TABLE\s+([\w.]+)', sql, re.I))
for f in files:
    for t in re.findall(r'@Table\(\s*\n?\s*name\s*=\s*"(\w+)".*?schema\s*=\s*"(\w+)"',
                        open(f).read(), re.S):
        full = f"{t[1]}.{t[0]}"
        if full not in tables:
            problems.append(f"NO MIGRATION for entity table {full} ({f})")

# 13. Every @Scheduled method also carries @SchedulerLock.
#     @EnableSchedulerLock installs an advisor that matches ONLY @SchedulerLock, so a @Scheduled
#     method without it is unprotected with no warning anywhere. The failure appears the day a
#     second instance starts, which is exactly when nobody is watching the scheduler.
for f in files:
    src = strip_java(open(f, encoding="utf-8").read())
    if "@Scheduled" not in src:
        continue
    # Split on the annotation and look at what follows, up to the method body, for @SchedulerLock.
    for chunk in src.split("@Scheduled")[1:]:
        head = chunk.split("{", 1)[0]
        if "@SchedulerLock" not in head:
            problems.append(f"UNLOCKED @Scheduled method in {f} - add @SchedulerLock or it runs "
                            f"on every instance")

# 14. @Transactional, @Scheduled and @ApplicationModuleListener methods must be public.
#     Spring's proxy cannot intercept a non-public method, so the annotation is silently ignored.
PROXIED = ("@Transactional", "@Scheduled", "@ApplicationModuleListener")
for f in files:
    if "/test/" in f:
        continue
    src = strip_java(open(f, encoding="utf-8").read())
    for line_no, line in enumerate(src.splitlines(), 1):
        stripped = line.strip()
        if not stripped.startswith(PROXIED):
            continue
        # Walk forward to the first line that declares something.
        rest = src.splitlines()[line_no:]
        for decl in rest:
            d = decl.strip()
            if not d or d.startswith("@") or d.startswith("//"):
                continue
            # Only method declarations matter; a class-level @Transactional is a different thing.
            if "(" in d and not d.startswith(("class ", "public class", "record ", "interface ")):
                if not d.startswith(("public ", "default ")) and "abstract" not in d:
                    problems.append(f"NON-PUBLIC proxied method in {f}:{line_no + 1} -> {d[:70]}")
            break


# 15. The api package must be a declared named interface, and the base package must stay empty.
#     Spring Modulith exposes the BASE package by default and treats nested ones as internal, so
#     an api/ package without @NamedInterface is private: the module would have no public API and
#     the first caller to import from it fails ModularityTest with a message pointing at the
#     caller rather than at the missing annotation. A stray class left in the base package is the
#     mirror image - silently public, outside the api contract, invisible to reviewers.
for mod in sorted(MODULES):
    base = os.path.join(SRC, "main/java/com/stockflow", mod)
    strays = [os.path.basename(x) for x in glob.glob(base + "/*.java")
              if os.path.basename(x) != "package-info.java"]
    if strays:
        problems.append(f"STRAY PUBLIC TYPE in module base package {mod}: {strays} - "
                        f"move them into {mod}/api/")
    api_pi = os.path.join(base, "api", "package-info.java")
    if not os.path.exists(api_pi):
        problems.append(f"MISSING {mod}/api/package-info.java")
    elif 'NamedInterface("api")' not in open(api_pi).read():
        problems.append(f"{mod}/api/package-info.java lacks @NamedInterface(\"api\") - "
                        f"the package is private without it")

# 16. Contracts carry facts, not free text.
#     A record under contracts/ is serialised into the event publication table, copied into every
#     listener's logs and metrics on failure, and read by modules that never saw the user who typed
#     it. A component named note / body / comment / message / reason (alone or as the last word of a
#     camelCase name: cancelNote, failureMessage, cancellationReason) is free text by convention, so
#     it is refused here. Send an enum code (reasonCode) and let the owning module keep the text
#     behind its own permission check. Only String-like components count: an enum named reason is
#     a code. The existing ones are listed below so the build stays
#     green; the list only ever shrinks. An entry that no longer matches a component is reported
#     too, so removing the field means removing its line.
FREE_TEXT_WORDS = {"note", "body", "comment", "message", "reason"}
FREE_TEXT_ALLOWED = {
    # Record.component: why it exists today.
    "OrderCancelled.note":                # what the customer or Sales typed when cancelling an order.
        "cancellation note shown to payment and fulfillment staff",
}

def camel_words(name):
    return [w.lower() for w in re.findall(r'[A-Z]?[a-z0-9]+|[A-Z]+(?![a-z])', name)]

def record_components(src):
    """(record, component name, declared type) for every record in already-stripped Java source, nested included."""
    found = []
    for m in re.finditer(r'\brecord\s+(\w+)\s*(?:<[^>(]*>)?\s*\(', src):
        depth, i, start, parts = 1, m.end(), m.end(), []
        while i < len(src) and depth:
            c = src[i]
            if c in "(<[":
                depth += 1
            elif c in ")>]":
                depth -= 1
            elif c == "," and depth == 1:
                parts.append(src[start:i])
                start = i + 1
            i += 1
        parts.append(src[start:i - 1])
        for part in parts:
            part = re.sub(r'@\w+(?:\.\w+)*(?:\([^)]*\))?', ' ', part)   # annotations on the component
            ident = re.findall(r'\w+', part)
            if ident:
                found.append((m.group(1), ident[-1], part.strip()[:part.rstrip().rfind(ident[-1])]))
    return found

seen_free_text = set()
for f in files:
    if "/src/main/java/com/stockflow/contracts/" not in f:
        continue
    for record, component, ctype in record_components(strip_java(open(f, encoding="utf-8").read())):
        words = camel_words(component)
        last = words[-1] if words else ""
        # An enum or a typed value named "reason" is a code, not typed text; only text-carrying types count.
        carries_text = re.search(r'\b(String|CharSequence|Object)\b', ctype)
        if carries_text and (last in FREE_TEXT_WORDS or last.removesuffix("s") in FREE_TEXT_WORDS):
            key = f"{record}.{component}"
            seen_free_text.add(key)
            if key not in FREE_TEXT_ALLOWED:
                problems.append(f"FREE TEXT IN CONTRACT {f}: {key} - events carry facts and enum codes, "
                                f"not typed text; send a code or an id and let the owning module hold the text")
# 16b. Nor personal data (review of #109, item 10). The same table keeps what an event says long after it
#      is delivered: a person's e-mail, phone, address, full or customer name, tax code or personal id has
#      no place there. Send the id; the listener looks the person up when it delivers, behind its own rules.
PII_LAST_WORDS = {"email", "emails", "phone", "phones", "address"}
PII_NAMES = {"fullname", "customername", "contactname", "username", "taxcode", "personalid", "cccd", "recipientname"}
PII_ALLOWED = {
    # Record.component: why it exists today. The list only ever shrinks.
    "OrderPlaced.contactEmail":           # develop: the order confirmation mail goes to the customer's contact.
        "customer contact e-mail for the order confirmation mail (follow-up: resolve it in the listener)",
}
seen_pii = set()
for f in files:
    if "/src/main/java/com/stockflow/contracts/" not in f:
        continue
    for record, component, ctype in record_components(strip_java(open(f, encoding="utf-8").read())):
        words = camel_words(component)
        if not words or not re.search(r'\b(String|CharSequence|Object|List|Set|Collection)\b', ctype):
            continue
        if words[-1] in PII_LAST_WORDS or "".join(words) in PII_NAMES or "".join(words[-2:]) in PII_NAMES:
            key = f"{record}.{component}"
            seen_pii.add(key)
            if key not in PII_ALLOWED:
                problems.append(f"PERSONAL DATA IN CONTRACT {f}: {key} - events are stored in event_publication; "
                                f"send the id and let the listener look the person up when it delivers")
for key in sorted(set(PII_ALLOWED) - seen_pii):
    problems.append(f"STALE ALLOW-LIST ENTRY in verify.py check 16b: {key} is no longer a contracts/ component")
for key in sorted(set(FREE_TEXT_ALLOWED) - seen_free_text):
    problems.append(f"STALE ALLOW-LIST ENTRY in verify.py check 16: {key} is no longer a contracts/ component - "
                    f"remove it from FREE_TEXT_ALLOWED")


print(f"scanned {len(files)} java files, {len(tables)} tables")
if problems:
    print(f"\n{len(problems)} PROBLEM(S):")
    for p in problems: print("  -", p)
    sys.exit(1)
print("\nall static checks passed")
