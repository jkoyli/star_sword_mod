package fixture;

/** defense 变体：模拟"我方注入"把 getHealth 换成 100。 */
public class Subject {
    public int getHealth() {
        return 100;
    }

    public String tag() {
        return "defense";
    }
}
