import cn.autoforged.star_sword_mod_1785589476.agent.GuardTransformer;
import cn.autoforged.star_sword_mod_1785589476.agent.MappingTable;
import cn.autoforged.star_sword_mod_1785589476.agent.Rules;

import java.util.ArrayList;
import java.util.List;

/**
 * P0-1 离线断言：身份守卫固定换到的 {@code ManagedServerPlayer} 必须进入 agent 的覆盖集。
 *
 * <p>要防的失败（报告 07 的 C2）：身份守卫把所有受保护玩家换成 {@code ManagedServerPlayer}，
 * 该类自己声明了 {@code getHealth}/{@code isDeadOrDying} 覆写，Cutter 按实际类链的一次性包装
 * 会落到它身上；如果它不在 {@link GuardTransformer#defaultTargets()} 或没有对应规则，
 * 它就成了“身份守卫自己制造出来的无人修复区”。
 *
 * <p>断言只查“目标规则存在且字段对得上”，不写死规则总数（规则表会增删）。
 * 另外校验内置 SRG 表能解析出 managed 类的生产环境方法名：reobf 产物里这两个覆写是
 * {@code m_21223_}/{@code m_21224_}（javap 已核对），缺映射会让规则在生产环境静默跳过。
 *
 * <p>运行：
 * <pre>
 * javac -encoding UTF-8 -d build/tools-test -cp agent/build/classes/java/main tools/ManagedIdentityRulesTest.java
 * java -cp "build/tools-test;agent/build/classes/java/main" ManagedIdentityRulesTest
 * </pre>
 */
public final class ManagedIdentityRulesTest {

    private static final String MANAGED =
            "cn.autoforged.star_sword_mod_1785589476.selfguard.identity.ManagedServerPlayer";
    private static final String MANAGED_LOCAL =
            "cn.autoforged.star_sword_mod_1785589476.client.ManagedLocalPlayer";

    private static int failures;

    public static void main(String[] args) {
        check("Rules.MANAGED_SERVER_PLAYER 常量 = ManagedServerPlayer 二进制名",
                MANAGED.equals(Rules.MANAGED_SERVER_PLAYER));
        check("GuardTransformer.defaultTargets() 包含 ManagedServerPlayer",
                GuardTransformer.defaultTargets().contains(MANAGED));

        List<Rules.Rule> rules = Rules.forMode(GuardTransformer.Mode.BRIDGE);

        Rules.Rule health = find(rules, "managed.getHealth");
        check("存在 managed.getHealth 规则", health != null);
        if (health != null) {
            check("managed.getHealth owner", MANAGED.equals(health.owner()));
            check("managed.getHealth method", "getHealth".equals(health.method()));
            check("managed.getHealth descriptor", "()F".equals(health.descriptor()));
            check("managed.getHealth Kind.REPLACE", health.kind() == Rules.Kind.REPLACE);
            check("managed.getHealth 调桥接 getHealthBody($0)",
                    health.body() != null && health.body().contains("getHealthBody($0)"));
        }

        Rules.Rule dead = find(rules, "managed.isDeadOrDying");
        check("存在 managed.isDeadOrDying 规则", dead != null);
        if (dead != null) {
            check("managed.isDeadOrDying owner", MANAGED.equals(dead.owner()));
            check("managed.isDeadOrDying method", "isDeadOrDying".equals(dead.method()));
            check("managed.isDeadOrDying descriptor", "()Z".equals(dead.descriptor()));
            check("managed.isDeadOrDying Kind.REPLACE", dead.kind() == Rules.Kind.REPLACE);
            check("managed.isDeadOrDying 调桥接 isDeadOrDying($0)",
                    dead.body() != null && dead.body().contains("isDeadOrDying($0)"));
        }

        check("未声明 managed.isAlive（本次 P0-1 无此必需项）", find(rules, "managed.isAlive") == null);

        check("Rules.MANAGED_LOCAL_PLAYER 常量 = ManagedLocalPlayer 二进制名",
                MANAGED_LOCAL.equals(Rules.MANAGED_LOCAL_PLAYER));
        check("GuardTransformer.defaultTargets() 包含 ManagedLocalPlayer",
                GuardTransformer.defaultTargets().contains(MANAGED_LOCAL));
        Rules.Rule localHealth = find(rules, "managed_local.getHealth");
        check("存在 managed_local.getHealth 规则", localHealth != null
                && MANAGED_LOCAL.equals(localHealth.owner())
                && "getHealth".equals(localHealth.method())
                && localHealth.kind() == Rules.Kind.REPLACE
                && localHealth.body() != null && localHealth.body().contains("getHealthBody($0)"));
        Rules.Rule localDead = find(rules, "managed_local.isDeadOrDying");
        check("存在 managed_local.isDeadOrDying 规则", localDead != null
                && MANAGED_LOCAL.equals(localDead.owner())
                && "isDeadOrDying".equals(localDead.method())
                && localDead.kind() == Rules.Kind.REPLACE
                && localDead.body() != null && localDead.body().contains("isDeadOrDying($0)"));

        MappingTable table = MappingTable.fallback();
        String owner = MANAGED.replace('.', '/');
        check("内置表解析 managed getHealth 为 SRG m_21223_",
                table.candidates(owner, "getHealth", "()F").contains("m_21223_"));
        check("内置表解析 managed isDeadOrDying 为 SRG m_21224_",
                table.candidates(owner, "isDeadOrDying", "()Z").contains("m_21224_"));
        String localOwner = MANAGED_LOCAL.replace('.', '/');
        check("内置表解析 managed_local getHealth 为 SRG m_21223_",
                table.candidates(localOwner, "getHealth", "()F").contains("m_21223_"));
        check("内置表解析 managed_local isDeadOrDying 为 SRG m_21224_",
                table.candidates(localOwner, "isDeadOrDying", "()Z").contains("m_21224_"));

        System.out.println(failures == 0 ? "ALL PASS" : "FAILED (" + failures + " 项)");
        if (failures != 0) {
            System.exit(1);
        }
    }

    private static Rules.Rule find(List<Rules.Rule> rules, String id) {
        List<Rules.Rule> hits = new ArrayList<>();
        for (Rules.Rule rule : rules) {
            if (id.equals(rule.id())) {
                hits.add(rule);
            }
        }
        if (hits.size() > 1) {
            check("规则 id 唯一：" + id, false);
        }
        return hits.isEmpty() ? null : hits.get(0);
    }

    private static void check(String what, boolean ok) {
        System.out.println((ok ? "  ok   " : "  FAIL ") + what);
        if (!ok) {
            failures++;
        }
    }

    private ManagedIdentityRulesTest() {
    }
}
