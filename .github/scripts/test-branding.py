"""Brand delivery contracts: catch broken icon references/exports and theme packaging.

Run with --frontend while building assets, without it to include Keycloak.
This checks deliverable boundaries, not browser layout or OAuth behavior.
"""
import argparse
import base64
from html.parser import HTMLParser
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET

from PIL import Image
import yaml

ROOT = Path(__file__).resolve().parents[2]
PUBLIC = ROOT / 'frontend/public'
BRAND = PUBLIC / 'brand'
THEME = ROOT / 'deploy/keycloak/themes/flash-ticket/login'


class IconLinks(HTMLParser):
    def __init__(self):
        super().__init__()
        self.icons = []

    def handle_starttag(self, tag, attrs):
        attributes = dict(attrs)
        if tag == 'link' and 'icon' in attributes.get('rel', ''):
            self.icons.append(attributes)


class FrontendBranding(unittest.TestCase):
    def test_browser_icon_references_resolve_to_brand_assets(self):
        parser = IconLinks()
        parser.feed((ROOT / 'frontend/index.html').read_text(encoding='utf-8'))
        self.assertGreaterEqual(len(parser.icons), 3)
        self.assertTrue(any(i.get('type') == 'image/svg+xml' for i in parser.icons))
        self.assertTrue(any(i['rel'] == 'apple-touch-icon' for i in parser.icons))
        for icon in parser.icons:
            self.assertTrue(icon['href'].startswith('/brand/'), icon['href'])
            self.assertTrue((PUBLIC / icon['href'].lstrip('/')).is_file(), icon['href'])

    def test_vector_is_self_contained_and_browser_safe(self):
        path = BRAND / 'flash-ticket-mark.svg'
        self.assertTrue(path.is_file(), 'canonical brand vector missing')
        svg = ET.parse(path).getroot()
        self.assertEqual(svg.attrib.get('viewBox'), '0 0 256 256')
        allowed = {'svg', 'title', 'desc', 'rect', 'ellipse', 'polygon', 'circle', 'path', 'g', 'defs', 'mask'}
        for element in svg.iter():
            self.assertIn(element.tag.split('}')[-1], allowed)
            for name, value in element.attrib.items():
                self.assertFalse(name.lower().startswith('on'))
                if name.endswith('href'):
                    self.assertTrue(value.startswith('#'))
        self.assertEqual((BRAND / 'favicon.svg').read_bytes(), path.read_bytes())

    def test_exports_have_upload_sizes_and_provider_compatible_backgrounds(self):
        for filename, size in [('flash-ticket-app-1024.png', 1024), ('flash-ticket-google-120.png', 120),
                               ('favicon-32.png', 32), ('apple-touch-icon.png', 180)]:
            with self.subTest(filename=filename):
                path = BRAND / filename
                self.assertTrue(path.is_file(), filename)
                self.assertLess(path.stat().st_size, 1_000_000)
                with Image.open(path) as image:
                    self.assertEqual(image.size, (size, size))
                    self.assertEqual(image.format, 'PNG')
                    if filename == 'flash-ticket-google-120.png':
                        self.assertEqual(image.convert('RGBA').getchannel('A').getextrema(), (255, 255))
                    if filename == 'flash-ticket-app-1024.png':
                        self.assertEqual(image.convert('RGBA').getchannel('A').getextrema(), (0, 255))
                    # An empty/solid square passes size checks but is not a usable mark.
                    self.assertGreater(len(image.convert('RGB').getcolors(size * size) or []), 2)
        self.assertTrue((BRAND / 'favicon.ico').is_file(), 'browser ICO missing')
        with Image.open(BRAND / 'favicon.ico') as image:
            self.assertTrue({(16, 16), (32, 32), (48, 48)}.issubset(image.ico.sizes()))

    def test_navbar_image_reference_resolves_without_duplicate_alt_text(self):
        navbar = (ROOT / 'frontend/src/components/layout/Navbar.tsx').read_text(encoding='utf-8')
        brand_image = re.search(r'<img\s+className="nav-brand-cat"[^>]+>', navbar)
        self.assertIsNotNone(brand_image)
        self.assertIn('src="/brand/flash-ticket-mark.svg"', brand_image[0])
        self.assertIn('alt=""', brand_image[0])
        self.assertTrue((BRAND / 'flash-ticket-mark.svg').is_file())


class KeycloakBranding(unittest.TestCase):
    def test_theme_resources_are_mounted_with_identical_bytes(self):
        config = yaml.safe_load((ROOT / 'deploy/k8s/keycloak/configmap.yaml').read_text(encoding='utf-8'))
        deployment = yaml.safe_load((ROOT / 'deploy/k8s/keycloak/deployment.yaml').read_text(encoding='utf-8'))
        volume = next(v for v in deployment['spec']['template']['spec']['volumes'] if v['name'] == 'theme')
        mounted = {item['path']: item['key'] for item in volume['configMap']['items']}
        expected = ['messages/messages_en.properties', 'messages/messages_vi.properties',
                    'resources/css/flash-ticket.css', 'theme.properties',
                    'resources/img/flash-ticket-mark.svg', 'resources/img/favicon.ico']
        for path in expected:
            with self.subTest(path=path):
                self.assertIn('login/' + path, mounted)
                key = mounted['login/' + path]
                if key in config.get('binaryData', {}):
                    payload = base64.b64decode(config['binaryData'][key], validate=True)
                else:
                    payload = config['data'][key].encode('utf-8')
                self.assertEqual(payload, (THEME / path).read_bytes())
        self.assertTrue((THEME / 'resources/img/flash-ticket-mark.svg').is_file(), 'theme mark missing')
        self.assertTrue((THEME / 'resources/img/favicon.ico').is_file(), 'theme favicon missing')
        self.assertEqual((THEME / 'resources/img/flash-ticket-mark.svg').read_bytes(),
                         (BRAND / 'flash-ticket-mark.svg').read_bytes())
        self.assertEqual((THEME / 'resources/img/favicon.ico').read_bytes(), (BRAND / 'favicon.ico').read_bytes())

    def test_theme_inherits_forms_and_favicon_fallback_exists(self):
        properties = dict(line.split('=', 1) for line in (THEME / 'theme.properties').read_text().splitlines()
                          if '=' in line and not line.startswith('#'))
        self.assertEqual(properties['parent'], 'keycloak')
        self.assertEqual(properties['import'], 'common/keycloak')
        self.assertIn('css/flash-ticket.css?v=flash-ticket-brand-1', properties['styles'])
        self.assertEqual(list(THEME.glob('*.ftl')), [], 'do not replace inherited authentication forms')
        self.assertTrue((THEME / 'resources/img/favicon.ico').is_file())
        css = (THEME / 'resources/css/flash-ticket.css').read_text(encoding='utf-8')
        for resource in re.findall(r'url\([\"\']?([^\)\"\']+)', css):
            if not resource.startswith('data:'):
                self.assertTrue((THEME / 'resources/css' / resource.split('?')[0]).resolve().is_file(), resource)


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--frontend', action='store_true')
    args = parser.parse_args()
    suite = unittest.TestSuite()
    suite.addTests(unittest.defaultTestLoader.loadTestsFromTestCase(FrontendBranding))
    if not args.frontend:
        suite.addTests(unittest.defaultTestLoader.loadTestsFromTestCase(KeycloakBranding))
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    raise SystemExit(0 if result.wasSuccessful() else 1)
