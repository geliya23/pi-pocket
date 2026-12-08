"""Native resource contract checks; do not substitute for Android/device validation."""
import pathlib
import re
import unittest
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parents[2]
RES = ROOT / 'android/app/src/main/res'
ANDROID = '{http://schemas.android.com/apk/res/android}'


def tokens(appearance='values'):
    return {node.attrib['name']: node.text for node in ET.parse(RES / appearance / 'native_tokens.xml').getroot()}


class NativeDesignTest(unittest.TestCase):
    def test_exact_light_and_dark_palette(self):
        for appearance, expected in [
            ('values', {'native_canvas': '#F6F6F4', 'native_ink': '#111113', 'native_tint': '#B4791F', 'native_glow': '#F2C97A', 'native_mist': '#DCE5EB'}),
            ('values-night', {'native_canvas': '#0B0B0D', 'native_ink': '#F5F5F7', 'native_tint': '#E9B45C', 'native_glow': '#F3CB84', 'native_mist': '#141A20'}),
        ]:
            actual = tokens(appearance)
            for name, value in expected.items():
                self.assertEqual(value, actual[name])
        self.assertEqual('#111113', tokens()['native_on_glow'])
        self.assertNotIn('native_on_glow', tokens('values-night'))

    def test_geometry_and_appearance_share_one_scale(self):
        actual = tokens()
        for role, value in [('tile', '24dp'), ('panel', '26dp'), ('hero', '28dp')]:
            self.assertEqual(value, actual['native_radius_' + role])
        self.assertEqual('14dp', actual['native_panel_gap'])
        self.assertEqual('17sp', actual['native_type_body'])
        night = ET.parse(RES / 'values-night/native_tokens.xml').getroot()
        self.assertTrue(all(node.tag == 'color' for node in night))

    def test_original_main_controls_and_types_preserved(self):
        nodes = ET.parse(RES / 'layout/activity_main.xml').getroot().iter()
        views = {node.attrib.get(ANDROID + 'id', '').split('/')[-1]: node for node in nodes}
        button_ids = 'sessions sessionActions settings models diagnostics stop history emptyAction extensionSuggestion outbox attach commands send'.split()
        text_ids = 'title extensionSubtitle status connectionDetail historyNotice imageNotice emptyTitle emptySubtitle taskState extensionPanel attachments'.split()
        for name in button_ids:
            self.assertEqual('Button', views[name].tag, name)
        for name in text_ids:
            self.assertEqual('TextView', views[name].tag, name)
        for name, kind in [('prompt', 'EditText'), ('sendMode', 'Spinner'), ('messages', 'androidx.recyclerview.widget.RecyclerView'), ('emptyState', 'LinearLayout')]:
            self.assertEqual(kind, views[name].tag)
        self.assertEqual('ScrollView', views['emptyScroll'].tag)

    def test_legacy_palette_only_aliases_tokens(self):
        for appearance in ['values', 'values-night']:
            for color in ET.parse(RES / appearance / 'colors.xml').getroot():
                self.assertTrue(color.text.startswith('@color/native_'), color.attrib['name'])

    def test_no_old_corner_radii_or_monospaced_interface(self):
        for path in (RES / 'drawable').glob('bg_*.xml'):
            text = path.read_text()
            self.assertFalse(re.search(r'android:radius="(?:12|14|16|18|20)dp"', text), path.name)
        renderer = ROOT / 'android/app/src/main/java/io/github/geliya23/pipocket/NativeMarkdownRenderer.kt'
        self.assertNotIn('TypefaceSpan("monospace")', renderer.read_text())


if __name__ == '__main__':
    unittest.main()
