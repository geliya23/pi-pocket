/** Actual Pi RPC UI exercise. No model calls, tools, shell, network or credentials. */
import type { ExtensionAPI } from "@earendil-works/pi-coding-agent";

export default function (pi: ExtensionAPI) {
    pi.registerCommand("pocket-native-ui-acceptance", {
        description: "Exercise native Pi RPC UI without inference (acceptance only)",
        handler: async (_args, ctx) => {
            ctx.ui.setTitle("Pocket native UI acceptance");
            ctx.ui.setStatus("pocket-acceptance", "等待人工交互");
            ctx.ui.setWidget("pocket-acceptance", ["实际 Pi UI 协议验收", "非模型推理"], { placement: "aboveEditor" });
            ctx.ui.setEditorText("Pocket UI suggestion");
            const choice = await ctx.ui.select("Pocket select", ["保留", "拒绝"], { timeout: 20_000 });
            const yes = await ctx.ui.confirm("Pocket confirm", "仅确认这项无副作用协议验收", { timeout: 20_000 });
            const no = await ctx.ui.confirm("Pocket cancel", "必须取消而非自动确认", { timeout: 20_000 });
            const input = await ctx.ui.input("Pocket input", "输入验收文本", { timeout: 20_000 });
            const edited = await ctx.ui.editor("Pocket editor", "原始文本\n第二行");
            const passed = choice === "保留" && yes === true && no === false
                && input === "Pocket input value" && edited === "修改文本\n第二行";
            ctx.ui.setStatus("pocket-acceptance", undefined);
            ctx.ui.setWidget("pocket-acceptance", undefined);
            ctx.ui.notify(passed ? "POCKET_NATIVE_UI_PASSED" : "POCKET_NATIVE_UI_FAILED", passed ? "info" : "error");
        },
    });
}
