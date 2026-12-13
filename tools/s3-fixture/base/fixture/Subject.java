package fixture;

/** S3′ 任务 0 的被测类：基线版本。attacker/defense 变体只改方法体，结构保持一致。 */
public class Subject {
    public int getHealth() {
        return 20;
    }

    public String tag() {
        return "base";
    }
}
