package fixture;

/** attacker 变体：模拟"覆盖源"把 getHealth 换成常量 1。 */
public class Subject {
    public int getHealth() {
        return 1;
    }

    public String tag() {
        return "attacker";
    }
}
