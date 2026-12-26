"""Publish explicit guides only; never crawl sibling repositories or runtime data."""
from pathlib import Path
import posixpath
import re
from urllib.parse import unquote, urlsplit
from mkdocs.exceptions import PluginError
from mkdocs.structure.files import File

ROOT = Path(__file__).resolve().parents[1]
GUIDES = ("CHANGELOG.md", "ui/README.md", "app/README.md", "integration/README.md", "examples/starter/README.md")
PUBLIC_CONTRACTS = (
    "contracts/openapi-local.json",
    "contracts/openapi-editing.json",
    "contracts/schemas/common.schema.json",
    "contracts/schemas/adapter.schema.json",
    "contracts/schemas/dataset.schema.json",
    "contracts/schemas/run.schema.json",
    "contracts/schemas/package.schema.json",
    "contracts/schemas/model-version-manifest.schema.json",
    "contracts/schemas/workspace-delivery.schema.json",
    "contracts/examples/package/manifest.json",
    "contracts/qualification/converters.json",
    "contracts/qualification/rules.json",
)
_LINK = re.compile(r"(?<!!)\[([^\]]+)\]\(([^)]+)\)")
# A step of a numbered list, a blank line, and then a line that is indented by one to three spaces.
_CUT_STEP = re.compile(r"^\d+\. .*\n(?:.+\n)*\n {1,3}(?=\S)", re.MULTILINE)
_sources = {}
_destinations = {}


def on_files(files, config):
    _sources.clear()
    _destinations.clear()
    for file in files:
        if file.is_documentation_page():
            source = Path(file.abs_src_path).resolve()
            _sources[file.src_uri] = source
            _destinations[source] = file.src_uri
    for name in GUIDES:
        source = ROOT / name
        files.append(File.generated(config, name, content=source.read_text()))
        _sources[name] = source
        _destinations[source] = name
    for name in PUBLIC_CONTRACTS:
        source = ROOT / name
        files.append(File.generated(config, name, content=source.read_bytes()))
        _destinations[source] = name
    return files


def on_page_markdown(markdown, page, config, files):
    source = _sources[page.file.src_uri]
    # GitHub keeps such a line in the step. The site's Markdown ends the list there, and numbers the next step 1.
    cut = _CUT_STEP.search(markdown)
    if cut:
        line = markdown.count("\n", 0, cut.end()) + 1
        raise PluginError(f"{source.relative_to(ROOT)}, line {line}: indent what belongs to a numbered step by four spaces")

    def rewrite(match):
        label, href = match.groups()
        url = urlsplit(href)
        if url.scheme or url.netloc or not url.path:
            return match.group(0)
        target = (source.parent / unquote(url.path)).resolve()
        destination = _destinations.get(target)
        if destination:
            relative = posixpath.relpath(destination, posixpath.dirname(page.file.src_uri) or ".")
            fragment = "#" + url.fragment if url.fragment else ""
            return f"[{label}]({relative}{fragment})"
        # Source-code and sibling-workspace references are paths, not website pages.
        # Keep their locations visible without copying code, fixtures or private data.
        location = posixpath.relpath(target.as_posix(), ROOT.as_posix())
        return f"{label} (`{location}`)"

    # Leave literal examples intact, including Markdown links inside fenced code.
    chunks = re.split(r"(^```[^\n]*\n.*?^```[^\n]*$)", markdown, flags=re.MULTILINE | re.DOTALL)
    return "".join(chunk if chunk.startswith("```") else _LINK.sub(rewrite, chunk) for chunk in chunks)
