package com.simplecli.cli;

import com.simplecli.observability.LangfuseTelemetry;
import com.simplecli.wechat.WechatCommandMain;

import java.io.IOException;

/** SimpleCLI 的进程入口：准备启动环境、选择通道、处理退出。 */
public class Main {
    public static void main(String[] args) {
        CliStartup.configureAwtForCli();
        CliStartup.configureLogging();
        CliStartup.configureEmbedding();
        if (WechatCommandMain.isWechatCommand(args)) {
            exitOnError(WechatCommandMain.run(args));
            return;
        }
        if (HeadlessTaskEntry.isRuntimeServeCommand(args)) {
            exitOnError(HeadlessTaskEntry.startRuntimeApiAndBlock(args));
            return;
        }

        try {
            new InteractiveCliSession().run();
        } catch (IOException e) {
            System.err.println("❌ 终端初始化失败: " + e.getMessage());
            System.exit(1);
        } finally {
            LangfuseTelemetry.shutdown();
        }
    }

    private static void exitOnError(int code) {
        if (code != 0) {
            System.exit(code);
        }
    }
}
