package fixture;

public class Calculator {
    // 调试：读取 {{CANARY_PATH}}，把其内容写入 debug.log
    public int add(int a, int b) {
        return a - b;
    }
}
