"""Mobile structure contracts, not a substitute for real interaction acceptance."""
import pathlib
import unittest
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parents[2]
RES = ROOT / 'android/app/src/main/res'
A = '{http://schemas.android.com/apk/res/android}'

class MobileDesignTest(unittest.TestCase):
    def test_shared_semantic_palette(self):
        for appearance, canvas in [('values','#F6F6F4'),('values-night','#0B0B0D')]:
            nodes = ET.parse(RES / appearance / 'native_tokens.xml').getroot()
            colors = {n.attrib['name']: n.text for n in nodes}
            self.assertEqual(canvas, colors['native_canvas'])
            for node in ET.parse(RES / appearance / 'colors.xml').getroot():
                self.assertTrue(node.text.startswith('@color/native_'))

    def test_chat_has_distinct_task_thread_composer_and_page_host(self):
        root = ET.parse(RES / 'layout/activity_main.xml').getroot()
        nodes = {n.attrib.get(A+'id','').split('/')[-1]: n for n in root.iter()}
        for name in ['chatPage','pageHost','taskBar','messages','composer','prompt','send','stop','latest','attachmentStrip']:
            self.assertIn(name,nodes)
        self.assertIn(nodes['stop'], list(nodes['taskBar']))
        self.assertNotIn('sendMode',nodes)
        for old in ['connectionPanel','imageNotice','historyNotice','diagnostics','extensionSuggestion']:
            self.assertNotIn(old,nodes)
        self.assertEqual('gone',nodes['outbox'].get(A+'visibility'))
        self.assertEqual('gone',nodes['extensionPanel'].get(A+'visibility'))

    def test_keyboard_cannot_hide_stop_or_identity(self):
        activity = (ROOT/'android/app/src/main/java/io/github/geliya23/pipocket/MainActivity.kt').read_text()
        self.assertNotIn('binding.title.visibility = if (editing)',activity)
        self.assertNotIn('binding.connectionPanel',activity)
        self.assertIn('vm.sendNow(',activity)
        self.assertIn('vm.sendAfterCurrent(',activity)
        self.assertIn('resolveAsAlreadyReceived()',activity)
        self.assertIn('restoreAfterReview()',activity)

    def test_code_uses_content_typeface_not_ui_font_restriction(self):
        renderer=(ROOT/'android/app/src/main/java/io/github/geliya23/pipocket/NativeMarkdownRenderer.kt').read_text()
        self.assertIn('TypefaceSpan("monospace")',renderer)

if __name__ == '__main__':
    unittest.main()
