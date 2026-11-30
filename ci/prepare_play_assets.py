"""Keep the bundled offline policies identical to the reviewed website text.

The reviewed policy is written for Google Play. Every store distribution bundles the same text with
the store named where the policy names Google Play, so the RuStore build never describes itself as a
Google Play build. `--site DIR` writes the static pages published by the privacy workflow.
"""
from html.parser import HTMLParser
from pathlib import Path
import argparse

ROOT = Path(__file__).resolve().parent.parent
SOURCE = ROOT / 'distribution/google-play/privacy.html'
REVIEWED_STORE = 'Google Play'
# Product flavor -> the store named in its bundled policy.
STORES = {'play': REVIEWED_STORE, 'rustore': 'RuStore'}
# Product flavor -> website page with its policy, relative to the published site.
PAGES = {'play': ('privacy.html', 'index.html'), 'rustore': ('rustore/privacy.html',)}


class PolicyText(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.sections = {}
        self.active = None
        self.href = None
    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        if tag == 'section':
            self.active = {'english': 'en', 'russian': 'ru'}.get(attrs.get('id'))
            if self.active:
                self.sections[self.active] = []
        if self.active and tag == 'a':
            self.href = attrs.get('href')
    def handle_data(self, data):
        if self.active:
            self.sections[self.active].append(data)
    def handle_endtag(self, tag):
        if not self.active:
            return
        if tag == 'a' and self.href and not self.href.startswith('mailto:'):
            self.sections[self.active].append(f' ({self.href})')
        if tag == 'a':
            self.href = None
        if tag in {'p', 'h2', 'h3', 'li'}:
            self.sections[self.active].append('\n\n')
        if tag == 'section':
            self.active = None


def store_html(html, flavor):
    """The reviewed policy page with the distribution's store named in place of Google Play."""
    store = STORES[flavor]
    if REVIEWED_STORE not in html:
        raise SystemExit(f'The reviewed policy no longer names {REVIEWED_STORE}; review the store variants')
    text = html.replace(REVIEWED_STORE, store)
    if store != REVIEWED_STORE and 'Google' in text:
        raise SystemExit(f'The {store} policy still mentions Google; review the store variants')
    return text


def policy_texts(html):
    policy = PolicyText()
    policy.feed(html)
    if set(policy.sections) != {'en', 'ru'}:
        raise SystemExit('Both policy languages are required')
    texts = {}
    for language, parts in policy.sections.items():
        paragraphs = [' '.join(part.split()) for part in ''.join(parts).split('\n\n')]
        texts[language] = '\n\n'.join(part for part in paragraphs if part).strip() + '\n'
    return texts


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument('--write', action='store_true')
    parser.add_argument('--site', type=Path, help='write the published policy pages to this directory')
    args = parser.parse_args(argv)
    html = SOURCE.read_text(encoding='utf-8-sig')
    for flavor in STORES:
        page = store_html(html, flavor)
        for language, text in policy_texts(page).items():
            path = ROOT / f'app/src/{flavor}/assets/privacy.{language}.txt'
            if args.write:
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(text, encoding='utf-8', newline='\n')
            elif not path.exists() or path.read_text(encoding='utf-8') != text:
                raise SystemExit(f'Bundled policy differs: {flavor}/{path.name}; run --write after review')
        if args.site:
            for name in PAGES[flavor]:
                target = args.site / name
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text(page, encoding='utf-8', newline='\n')
    print('All offline store policies match the website text')


if __name__ == '__main__':
    main()
