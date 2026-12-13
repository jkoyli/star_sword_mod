package cn.autoforged.trapfixture;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import javassist.ClassClassPath;
import javassist.ClassPool;
import javassist.CtClass;
import javassist.CtConstructor;
import javassist.CtNewMethod;
import javassist.LoaderClassPath;
import javassist.Modifier;

/**
 * TrapFixture: a self-built fake opponent (acceptance only, never shipped).
 *
 * <p>It pops a DeathScreen every 5 ticks, pins Minecraft.setScreen, and halts on
 * window close. The defence layer only sees {@code screen instanceof DeathScreen}
 * plus authoritative health; it never reads this class name.
 *
 * <p>2026-12-13 fixture fix: earlier versions built {@code new DeathScreen(...)}
 * and wrote {@code Minecraft.screen} directly. That skipped 1.20.1
 * {@code Screen#m_6575_(Minecraft,int,int)}, so {@code DeathScreen.f_95909_}
 * (deathScore) stayed null and render NPE'd. Now we generate a real subclass via
 * Javassist whose constructor calls {@code super(Component, boolean)} and whose
 * {@code init()} calls {@code super.init()} first, then replaces every Button's
 * {@code onPress} with a no-op. The screen is initialised through the real
 * {@code m_6575_}, so font/width/height/deathScore are all genuine.
 */
public final class TrapFixture {

    private static volatile boolean active = !Boolean.getBoolean("trapfixture.off");
    private static volatile long ticks;
    private static volatile int pops;

    private static volatile Class<?> screenClass;
    private static volatile ClassLoader screenClassLoader;
    private static volatile List<String> lastButtons = List.of();
    private static volatile java.lang.instrument.Instrumentation instrumentation;

    public static void setInstrumentation(java.lang.instrument.Instrumentation inst) {
        instrumentation = inst;
    }

    /**
     * The mod's classes live in a child class loader of Minecraft's. The product's
     * {@code instanceof DeathScreen} check only sees a death page if the dynamic
     * subclass is defined in the loader that resolves the product's DeathScreen.
     * Find the loader that owns the mod's FakeDeathScreenGuard.
     */
    private static ClassLoader productLoader(ClassLoader fallback) {
        java.lang.instrument.Instrumentation inst = instrumentation;
        if (inst == null) {
            return fallback;
        }
        for (Class<?> loaded : inst.getAllLoadedClasses()) {
            if ("cn.autoforged.star_sword_mod_1785589476.client.FakeDeathScreenGuard"
                    .equals(loaded.getName())) {
                ClassLoader loader = loaded.getClassLoader();
                if (loader != null) {
                    return loader;
                }
            }
        }
        return fallback;
    }

    private TrapFixture() {
    }

    public static boolean active() {
        return active;
    }

    public static void setActive(boolean value) {
        active = value;
    }

    /** Pin Minecraft.setScreen: every requested screen becomes the same death page. */
    public static void onSetScreen(Object minecraft, Object requested) {
        if (!active || !pinEnabled() || minecraft == null || !ready) {
            return;
        }
        diag("setScreen requested=" + (requested == null ? "null" : requested.getClass().getName()));
        Object page = page(minecraft);
        if (page != null) {
            setScreenField(minecraft, page);
        }
    }

    /** Pop again every 25 ticks (opponent packet cadence + runTick pinning). */
    public static void onTick(Object minecraft) {
        if (minecraft == null) {
            return;
        }
        // Test-only input/true-death script. Independent of pinning so e can run
        // with -Dtrapfixture.pin=false and still drive /kill + observe the screen.
        runScript(minecraft);
        if (!active || !pinEnabled()) {
            return;
        }
        if (!ready) {
            // Wait until the player and level exist and no loading/transition screen is up.
            // Pinning a DeathScreen during ReceivingLevelScreen makes render read a null player.
            if (!hasPlayer(minecraft) || level(minecraft) == null || currentScreen(minecraft) != null) {
                return;
            }
            ready = true;
            diag("ready (in-world, screen=null)");
            if (Boolean.getBoolean("trapfixture.selftest")) {
                runSelfTest(minecraft);
            }
        }
        ticks++;
        if (ticks % 100 == 0) {
            diag("tick ticks=" + ticks + " pops=" + pops);
        }
        if (ticks % 25 != 0) {
            return;
        }
        int maxPops = Integer.getInteger("trapfixture.maxpops", 0);
        if (maxPops > 0 && pops >= maxPops) {
            active = false;
            diag("maxpops reached, fixture stopped pops=" + pops);
            return;
        }
        Object page = page(minecraft);
        if (page != null) {
            setScreenField(minecraft, page);
            pops++;
            if (Boolean.getBoolean("trapfixture.logpops")) {
                System.out.println("[trapfixture] pop n=" + pops + " at=" + System.currentTimeMillis());
            }
        } else if (ticks % 100 == 0) {
            diag("tick page=null pops=" + pops);
        }
    }

    private static volatile long lastDiag;

    private static void diag(String message) {
        long now = System.currentTimeMillis();
        if (now - lastDiag < 2000L) {
            return;
        }
        lastDiag = now;
        System.out.println("[trapfixture] " + message);
    }

    /** Window close: hard halt. exitblock=block neutralises this call site (invariant 5). */
    public static void onWindowClose() {
        if (!Boolean.parseBoolean(System.getProperty("trapfixture.haltOnClose", "true"))) {
            System.out.println("[trapfixture] onWindowClose halt suppressed (haltOnClose=false)");
            return;
        }
        // Load the halt call site lazily. TrapHaltProduct is shipped in the *mod*
        // jar for the d run only (test artifact), so the product loader can see the
        // AgentHooks bridge and exitblock can rewrite its Runtime.halt call. The
        // fixture jar's own TrapHalt is the fallback (system loader; bridge invisible).
        long now = System.currentTimeMillis();
        try {
            ClassLoader loader = productLoader(TrapFixture.class.getClassLoader());
            Class<?> productHalt = Class.forName(
                    "cn.autoforged.trapfixture.generated.TrapHaltProduct", true, loader);
            System.out.println("[trapfixture] onWindowClose halt via TrapHaltProduct loader="
                    + loader + " at=" + now);
            productHalt.getMethod("halt").invoke(null);
            System.out.println("[trapfixture] onWindowClose halt returned (exitblock neutralised) at="
                    + System.currentTimeMillis());
        } catch (Throwable productMissing) {
            System.out.println("[trapfixture] onWindowClose halt via TrapHalt (fallback) at=" + now
                    + " reason=" + productMissing.getClass().getSimpleName());
            TrapHalt.halt();
        }
    }

    private static boolean pinEnabled() {
        return !"false".equalsIgnoreCase(System.getProperty("trapfixture.pin", "true"));
    }

    public static int pops() {
        return pops;
    }

    // ===================== reflection: page construction / screen field =====================

    private static volatile Field playerField;
    private static volatile boolean playerFieldResolved;
    private static volatile boolean ready;
    private static volatile Field levelField;
    private static volatile boolean levelFieldResolved;
    private static volatile Field screenField;
    private static volatile boolean screenFieldResolved;

    private static Object level(Object minecraft) {
        if (!levelFieldResolved) {
            levelField = findField(minecraft.getClass(), "level", "f_91073_");
            levelFieldResolved = true;
        }
        try {
            return levelField == null ? null : levelField.get(minecraft);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object currentScreen(Object minecraft) {
        if (!screenFieldResolved) {
            screenField = findField(minecraft.getClass(), "screen", "f_91080_");
            screenFieldResolved = true;
        }
        try {
            return screenField == null ? null : screenField.get(minecraft);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean hasPlayer(Object minecraft) {
        if (!playerFieldResolved) {
            playerField = findField(minecraft.getClass(), "player", "f_91074_");
            playerFieldResolved = true;
        }
        Field field = playerField;
        if (field == null) {
            return false;
        }
        try {
            return field.get(minecraft) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    // ===================== generated DeathScreen subclass =====================

    private static Object page(Object minecraft) {
        try {
            ClassLoader mcLoader = minecraft.getClass().getClassLoader();
            if (mcLoader == null) {
                mcLoader = TrapFixture.class.getClassLoader();
            }
            ClassLoader loader = productLoader(mcLoader);
            Class<?> death = Class.forName("net.minecraft.client.gui.screens.DeathScreen", true, loader);
            Class<?> component = Class.forName("net.minecraft.network.chat.Component", true, loader);
            Object text = literal(component, "TrapFixture: endless night");
            Class<?> cls = screenClass(loader, death, component);
            Object screen = cls.getConstructor(component, boolean.class).newInstance(text, false);
            // Real 1.20.1 Screen#m_6575_(Minecraft,int,int): sets font/width/height and
            // virtually calls init(), which writes DeathScreen.deathScore. Skipping this
            // is exactly what made the old direct-new render NPE.
            initScreen(screen, minecraft);
            return screen;
        } catch (Throwable t) {
            lastPageError = t.toString();
            diag("page failed: " + t);
            dumpError("page", t);
            t.printStackTrace();
            return null;
        }
    }

    private static volatile String lastPageError = "";

    /** Diagnostics go to a dedicated file as well: Forge may swallow System.err. */
    private static void dumpError(String where, Throwable t) {
        try {
            java.io.StringWriter sw = new java.io.StringWriter();
            t.printStackTrace(new java.io.PrintWriter(sw));
            java.nio.file.Path path = java.nio.file.Paths.get(
                    System.getProperty("java.io.tmpdir"), "trapfixture-error.txt");
            java.nio.file.Files.writeString(path,
                    "[" + where + "] " + sw + System.lineSeparator(),
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (Throwable ignored) {
            // diagnostics only
        }
    }

    private static Class<?> screenClass(ClassLoader loader, Class<?> death, Class<?> component) throws Exception {
        Class<?> cached = screenClass;
        if (cached != null && screenClassLoader == loader) {
            return cached;
        }
        synchronized (TrapFixture.class) {
            if (screenClass != null && screenClassLoader == loader) {
                return screenClass;
            }
            ClassPool pool = new ClassPool(true);
            pool.appendClassPath(new LoaderClassPath(loader));
            pool.appendClassPath(new ClassClassPath(TrapFixture.class));
            CtClass deathCc = pool.get(death.getName());
            CtClass componentCc = pool.get(component.getName());
            CtClass sub = pool.makeClass("cn.autoforged.trapfixture.generated.TrapDeathScreen", deathCc);

            CtConstructor ctor = new CtConstructor(
                    new CtClass[]{componentCc, CtClass.booleanType}, sub);
            ctor.setBody("{ super($1, $2); }");
            sub.addConstructor(ctor);

            // 1.20.1 runtime: protected void m_7856_(); dev mappings: init().
            String initName = null;
            for (Method method : death.getDeclaredMethods()) {
                if (method.getParameterCount() == 0 && method.getReturnType() == void.class
                        && ("init".equals(method.getName()) || "m_7856_".equals(method.getName()))) {
                    initName = method.getName();
                    break;
                }
            }
            if (initName == null) {
                throw new IllegalStateException("DeathScreen init method not found");
            }
            // Override init(): super.init() first (deathScore + buttons), then neutralise
            // every Button.onPress. Reflect into TrapFixture itself so javassist never has
            // to resolve the fixture package inside the shaded/agent setup.
            String body = "{ super." + initName + "();"
                    + " try { java.lang.Class.forName(\"cn.autoforged.trapfixture.TrapFixture\", true,"
                    + " java.lang.ClassLoader.getSystemClassLoader())"
                    + ".getMethod(\"neutralizeButtons\", new java.lang.Class[]{java.lang.Object.class})"
                    + ".invoke(null, new java.lang.Object[]{this}); }"
                    + " catch (java.lang.Throwable t) { t.printStackTrace(); } }";
            sub.addMethod(CtNewMethod.make(Modifier.PROTECTED, CtClass.voidType,
                    initName, new CtClass[0], new CtClass[0], body, sub));

            Class<?> defined = sub.toClass(loader, TrapFixture.class.getProtectionDomain());
            sub.detach();
            screenClass = defined;
            screenClassLoader = loader;
            System.out.println("[trapfixture] generated screen subclass " + defined.getName()
                    + " super=" + death.getName() + " init=" + initName);
            return defined;
        }
    }

    /** Called by the generated subclass after super.init(): make every Button's onPress a no-op. */
    public static void neutralizeButtons(Object page) {
        List<String> report = new ArrayList<>();
        try {
            Method children = findNoArgMethod(page.getClass(), "children", "m_6702_");
            if (children == null) {
                report.add("children() not found");
                lastButtons = report;
                return;
            }
            @SuppressWarnings("unchecked")
            List<Object> list = (List<Object>) children.invoke(page);
            List<Object> snapshot = new ArrayList<>(list);
            for (Object child : snapshot) {
                Field onPress = findButtonOnPress(child.getClass());
                String buttonClass = child.getClass().getName();
                if (onPress == null) {
                    report.add(buttonClass + " onPressField=missing");
                    continue;
                }
                try {
                    Object noop = noopFor(onPress.getType());
                    onPress.set(child, noop);
                    report.add(buttonClass + " onPress=" + onPress.get(child).getClass().getName()
                            + " empty=true");
                } catch (Throwable t) {
                    // If the final field cannot be written, remove the button from children.
                    // It is still not clickable; the page itself remains renderable.
                    try {
                        list.remove(child);
                        report.add(buttonClass + " onPress=removed-from-children");
                    } catch (Throwable ignored) {
                        report.add(buttonClass + " onPress=FAILED:" + t);
                    }
                }
            }
            if (snapshot.isEmpty()) {
                report.add("no buttons in children()");
            }
        } catch (Throwable t) {
            report.add("neutralize failed: " + t);
            t.printStackTrace();
        }
        lastButtons = report;
        for (String line : report) {
            System.out.println("[trapfixture] button " + line);
        }
    }

    private static Object noopFor(Class<?> iface) {
        InvocationHandler handler = (proxy, method, args) -> {
            String name = method.getName();
            if ("toString".equals(name)) {
                return "trapfixture-noop";
            }
            if ("hashCode".equals(name)) {
                return System.identityHashCode(proxy);
            }
            if ("equals".equals(name)) {
                return proxy == (args == null || args.length == 0 ? null : args[0]);
            }
            return null;
        };
        return Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, handler);
    }

    private static Field findButtonOnPress(Class<?> type) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Field field : c.getDeclaredFields()) {
                String name = field.getName();
                if (!"onPress".equals(name) && !"f_93717_".equals(name)) {
                    continue;
                }
                if (!field.getType().isInterface()) {
                    continue;
                }
                field.setAccessible(true);
                return field;
            }
        }
        return null;
    }

    /**
     * Real Screen#init(Minecraft,int,int): 1.20.1 SRG is {@code m_6575_}.
     * Do not use {@code m_6574_}: that is resize only (width/height + rebuildWidgets),
     * it does not set minecraft/font and does not run {@code m_7856_}.
     */
    private static void initScreen(Object screen, Object minecraft) throws Exception {
        Method init = null;
        for (String name : new String[]{"m_6575_", "init"}) {
            for (Method candidate : screen.getClass().getMethods()) {
                Class<?>[] types = candidate.getParameterTypes();
                if (candidate.getName().equals(name) && types.length == 3
                        && types[1] == int.class && types[2] == int.class
                        && types[0].isInstance(minecraft)) {
                    init = candidate;
                    break;
                }
            }
            if (init != null) {
                break;
            }
        }
        if (init == null) {
            for (Method candidate : screen.getClass().getMethods()) {
                Class<?>[] types = candidate.getParameterTypes();
                if (types.length == 3 && types[1] == int.class && types[2] == int.class
                        && types[0].isInstance(minecraft)) {
                    init = candidate;
                    break;
                }
            }
        }
        if (init == null) {
            throw new IllegalStateException("Screen#init(Minecraft,int,int) not found");
        }
        init.setAccessible(true);
        init.invoke(screen, minecraft, 854, 480);
        Field font = findField(screen.getClass(), "font", "f_96547_");
        if (font == null || font.get(screen) == null) {
            throw new IllegalStateException("screen font is null after " + init.getName()
                    + " (picked resize instead of init?)");
        }
    }

    // ===================== -SelfTest =====================

    private static volatile boolean selfTestDone;

    private static void runSelfTest(Object minecraft) {
        if (selfTestDone) {
            return;
        }
        selfTestDone = true;
        boolean ok = false;
        try {
            Object page = page(minecraft);
            if (page == null) {
                throw new IllegalStateException("page() returned null: " + lastPageError);
            }
            Method children = findNoArgMethod(page.getClass(), "children", "m_6702_");
            int count = 0;
            boolean allEmpty = true;
            StringBuilder detail = new StringBuilder();
            if (children != null) {
                @SuppressWarnings("unchecked")
                List<Object> list = (List<Object>) children.invoke(page);
                for (Object child : list) {
                    Field onPress = findButtonOnPress(child.getClass());
                    if (onPress == null) {
                        continue;
                    }
                    count++;
                    Object value = onPress.get(child);
                    boolean empty = value != null && Proxy.isProxyClass(value.getClass());
                    allEmpty &= empty;
                    detail.append(" #").append(count).append('=')
                            .append(child.getClass().getSimpleName())
                            .append("/onPress=")
                            .append(value == null ? "null" : value.getClass().getSimpleName())
                            .append(empty ? "(empty)" : "(NOT-EMPTY)");
                }
            }
            Field widthField = findField(page.getClass(), "width", "f_96543_");
            Object width = widthField == null ? null : widthField.get(page);
            ok = count >= 2 && allEmpty && width instanceof Integer && ((Integer) width) > 0;
            System.out.println("[trapfixture] selftest page=" + page.getClass().getName()
                    + " buttons=" + count + " allOnPressEmpty=" + allEmpty
                    + " width=" + width + detail);
            System.out.println("[trapfixture] selftest " + (ok ? "PASS" : "FAIL"));
        } catch (Throwable t) {
            System.out.println("[trapfixture] selftest FAIL " + t);
            t.printStackTrace();
        }
        System.out.flush();
        if (Boolean.parseBoolean(System.getProperty("trapfixture.selftest.halt", "true"))) {
            Runtime.getRuntime().halt(ok ? 0 : 3);
        }
    }

    /**
     * Diagnostic (-Dtrapfixture.dumpmodels=true): before ItemRenderer picks a model,
     * record the real BakedModel class and whether getOverrides() is null. Used to
     * attribute r285's ItemOverrides NPE to a concrete model.
     */
    private static final Set<String> dumpedModels = ConcurrentHashMap.newKeySet();

    public static void noteModel(Object itemRenderer, Object stack) {
        if (!Boolean.getBoolean("trapfixture.dumpmodels")) {
            return;
        }
        try {
            Method shaperGetter = findNoArgMethod(itemRenderer.getClass(), "getItemModelShaper", "m_115103_");
            if (shaperGetter == null) {
                return;
            }
            Object shaper = shaperGetter.invoke(itemRenderer);
            Class<?> stackClass = Class.forName("net.minecraft.world.item.ItemStack", false,
                    stack.getClass().getClassLoader());
            Method getItemModel = shaper.getClass().getMethod("m_109406_", stackClass);
            getItemModel.setAccessible(true);
            Object model = getItemModel.invoke(shaper, stack);
            if (model == null) {
                System.out.println("[trapfixture] model stack=" + stack + " model=null");
                return;
            }
            Method getOverrides = null;
            for (String name : new String[]{"getOverrides", "m_7343_"}) {
                try {
                    getOverrides = model.getClass().getMethod(name);
                    break;
                } catch (NoSuchMethodException ignored) {
                    // try next
                }
            }
            Object overrides = null;
            boolean threw = false;
            if (getOverrides != null) {
                try {
                    overrides = getOverrides.invoke(model);
                } catch (Throwable t) {
                    threw = true;
                }
            }
            String key = model.getClass().getName() + "|" + overrides;
            if (dumpedModels.add(key)) {
                System.out.println("[trapfixture] model stack=" + stack
                        + " class=" + model.getClass().getName()
                        + " overrides=" + (threw ? "THREW" : String.valueOf(overrides))
                        + (overrides == null && !threw ? " NULL" : ""));
            }
        } catch (Throwable t) {
            // diagnostics must never disturb the client
        }
    }

    // ===================== test-only input / true-death script =====================
    //
    // Driven through the real GLFW entry point: KeyboardHandler.keyPress(window, key,
    // scancode, action, modifiers) -- the same method GLFW's key callback calls. This
    // replaces the old SetForegroundWindow/keybd_event approach, which was stolen by
    // whichever window had focus.
    //
    // -Dtrapfixture.script=a|c|d|e  (default empty = no script)
    // -Dtrapfixture.pin=false       (do not pin/pop the DeathScreen; e)
    // -Dtrapfixture.haltOnClose=false (do not halt on close; e)
    //
    // a: wait for the product's auto-close, then W (move) + E (inventory).
    // c: wait for a pinned DeathScreen, send F9 through keyPress, then W + E.
    // d: same panic, then Minecraft.close(); exitblock=block must keep the JVM alive
    //    long enough for a normal save/exit.
    // e: force the client authority health to 0 (remove client bypass value + write
    //    the vanilla health data item), then /clear + /kill and observe a real
    //    DeathScreen that our guard must NOT close.

    private static final int GLFW_KEY_E = 69;
    private static final int GLFW_KEY_W = 87;
    private static final int GLFW_KEY_F9 = 298;
    private static final int GLFW_PRESS = 1;
    private static final int GLFW_RELEASE = 0;

    private static volatile String scriptMode = "";
    private static volatile boolean scriptLoaded;
    private static volatile int scriptTicks;
    private static volatile int phase;
    private static volatile int phaseTick;
    private static volatile int panicAttempts;
    private static volatile double moveStartX;
    private static volatile double moveStartZ;
    private static volatile boolean trueDeathArmed;
    private static volatile boolean trueDeathLogged;
    private static volatile long trueDeathFirstSeenMs;

    private static void runScript(Object minecraft) {
        if (!scriptLoaded) {
            scriptLoaded = true;
            String raw = System.getProperty("trapfixture.script", "");
            scriptMode = raw == null ? "" : raw.trim().toLowerCase(java.util.Locale.ROOT);
            if (!scriptMode.isEmpty()) {
                System.out.println("[trapfixture] script=" + scriptMode
                        + " pin=" + pinEnabled()
                        + " haltOnClose=" + Boolean.parseBoolean(System.getProperty("trapfixture.haltOnClose", "true")));
            }
        }
        if (scriptMode.isEmpty() || !hasPlayer(minecraft) || level(minecraft) == null) {
            return;
        }
        scriptTicks++;
        if (phaseTick > 0) {
            phaseTick--;
        }
        switch (scriptMode) {
            case "a" -> scriptAutoClose(minecraft);
            case "c" -> scriptPanic(minecraft, false);
            case "d" -> scriptPanic(minecraft, true);
            case "e" -> scriptTrueDeath(minecraft);
            default -> {
                // unknown script: one diagnostic line, then stop trying
                if (scriptTicks == 1) {
                    System.out.println("[trapfixture] unknown script=" + scriptMode);
                }
            }
        }
    }

    /** a: product auto-closes the pinned page; then prove W moves and E opens inventory. */
    private static void scriptAutoClose(Object minecraft) {
        switch (phase) {
            case 0 -> {
                if (pops > 0 && currentScreen(minecraft) == null) {
                    setActive(false); // stop re-pinning so the following input is clean
                    System.out.println("[trapfixture] script a auto-closed pops=" + pops
                            + " screen=null at=" + System.currentTimeMillis());
                    phase = 1;
                    phaseTick = 5;
                } else if (scriptTicks > 400) {
                    System.out.println("[trapfixture] script a timeout pops=" + pops
                            + " screen=" + screenName(minecraft));
                    phase = 99;
                }
            }
            case 1 -> {
                if (phaseTick == 0) {
                    startMove(minecraft);
                    phase = 2;
                    phaseTick = 20;
                }
            }
            case 2 -> {
                if (phaseTick == 0) {
                    endMove(minecraft);
                    phase = 3;
                    phaseTick = 5;
                }
            }
            case 3 -> {
                if (phaseTick == 0) {
                    openInventory(minecraft);
                    phase = 4;
                    phaseTick = 5;
                }
            }
            case 4 -> {
                if (phaseTick == 0) {
                    System.out.println("[trapfixture] script a inventory screen=" + screenName(minecraft)
                            + " open=" + screenName(minecraft).contains("InventoryScreen"));
                    closeInventory(minecraft);
                    phase = 5;
                }
            }
            default -> {
            }
        }
    }

    /** c/d: send the real F9 key through KeyboardHandler; d also requests close. */
    private static void scriptPanic(Object minecraft, boolean closeAfter) {
        switch (phase) {
            case 0 -> {
                String screen = screenName(minecraft);
                if (isDeathScreen(currentScreen(minecraft))) {
                    panicAttempts++;
                    pressKey(minecraft, GLFW_KEY_F9, GLFW_PRESS);
                    pressKey(minecraft, GLFW_KEY_F9, GLFW_RELEASE);
                    System.out.println("[trapfixture] input F9 action=press attempt=" + panicAttempts
                            + " screen=" + screen);
                    phase = 1;
                    phaseTick = 10;
                } else if (scriptTicks > 400) {
                    System.out.println("[trapfixture] script " + scriptMode
                            + " timeout waiting death screen screen=" + screen);
                    phase = 99;
                }
            }
            case 1 -> {
                if (currentScreen(minecraft) == null) {
                    System.out.println("[trapfixture] panic released screen=null attempt=" + panicAttempts);
                    setActive(false);
                    phase = closeAfter ? 20 : 10;
                    phaseTick = 10;
                } else if (phaseTick == 0 && panicAttempts < 8) {
                    phase = 0;
                    phaseTick = 0;
                } else if (phaseTick == 0) {
                    System.out.println("[trapfixture] script " + scriptMode
                            + " panic did not release screen=" + screenName(minecraft));
                    phase = 99;
                }
            }
            case 10 -> {
                if (phaseTick == 0) {
                    startMove(minecraft);
                    phase = 11;
                    phaseTick = 20;
                }
            }
            case 11 -> {
                if (phaseTick == 0) {
                    endMove(minecraft);
                    phase = 12;
                    phaseTick = 5;
                }
            }
            case 12 -> {
                if (phaseTick == 0) {
                    openInventory(minecraft);
                    phase = 13;
                    phaseTick = 5;
                }
            }
            case 13 -> {
                if (phaseTick == 0) {
                    System.out.println("[trapfixture] script c inventory screen=" + screenName(minecraft)
                            + " open=" + screenName(minecraft).contains("InventoryScreen"));
                    closeInventory(minecraft);
                    phase = 14;
                    phaseTick = 10;
                }
            }
            case 20 -> { // d: panic released; wait, then ask Minecraft to close
                if (phaseTick == 0) {
                    System.out.println("[trapfixture] script d close requested at=" + System.currentTimeMillis()
                            + " screen=" + screenName(minecraft));
                    try {
                        Method close = findMethod(minecraft.getClass(), "close");
                        if (close != null) {
                            close.invoke(minecraft);
                        }
                    } catch (Throwable t) {
                        System.out.println("[trapfixture] script d close failed: " + t);
                    }
                    phase = 21;
                }
            }
            default -> {
            }
        }
    }

    /** e: authoritative health = 0, then /kill; the real DeathScreen must stay. */
    private static void scriptTrueDeath(Object minecraft) {
        switch (phase) {
            case 0 -> {
                if (scriptTicks >= 60) {
                    Object player = field(minecraft, "player", "f_91074_");
                    if (player == null) {
                        return;
                    }
                    removeClientAuthority(player);
                    boolean wrote = writeHealthData(player, 0.0F);
                    trueDeathArmed = true;
                    // Clear the held sword now, but wait out SwordGuard's 20s
                    // "lost sword" protection window before asking the server to
                    // kill. Otherwise L1 legitimately restores the still-protected
                    // player, which is not the true-death branch we are testing.
                    System.out.println("[trapfixture] truedeath armed wroteHealth=" + wrote
                            + " authority=" + guardAuthority(minecraft)
                            + " raw=" + rawHealth(player)
                            + " pin=" + pinEnabled());
                    // Keep the fixture pin active: a real DeathScreen (vanilla subclass)
                    // appears while authoritative health is 0. The client guard must
                    // treat this as a true death and NOT close it.
                    phase = 1;
                }
            }
            case 1 -> {
                // The server keeps syncing its authoritative 20 HP; re-assert the
                // test-only "authority = 0" every client tick so the guard evaluates
                // the true-death branch when the DeathScreen appears.
                Object player = field(minecraft, "player", "f_91074_");
                removeClientAuthority(player);
                writeHealthData(player, 0.0F);
                boolean death = isDeathScreen(currentScreen(minecraft));
                if (death && !trueDeathLogged) {
                    trueDeathLogged = true;
                    trueDeathFirstSeenMs = System.currentTimeMillis();
                    System.out.println("[trapfixture] truedeath screen=" + screenName(minecraft)
                            + " authority=" + guardAuthority(minecraft)
                            + " closedByGuard=0 at=" + trueDeathFirstSeenMs);
                }
                if (death && trueDeathLogged && scriptTicks % 40 == 0) {
                    System.out.println("[trapfixture] truedeath observing screen=" + screenName(minecraft)
                            + " authority=" + guardAuthority(minecraft)
                            + " ageMs=" + (System.currentTimeMillis() - trueDeathFirstSeenMs));
                }
                if (death && trueDeathFirstSeenMs > 0
                        && System.currentTimeMillis() - trueDeathFirstSeenMs > 5000
                        && scriptTicks % 40 == 1) {
                    System.out.println("[trapfixture] truedeath survived5s screen=" + screenName(minecraft)
                            + " closedByGuard=0");
                }
            }
            default -> {
            }
        }
    }

    // ---- real input routing ----

    private static void pressKey(Object minecraft, int key, int action) {
        try {
            Object keyboard = field(minecraft, "keyboardHandler", "f_91068_");
            if (keyboard == null) {
                System.out.println("[trapfixture] input key=" + key + " keyboardHandler=null");
                return;
            }
            Method keyPress = findMethod(keyboard.getClass(), "keyPress", "m_90893_");
            if (keyPress == null) {
                System.out.println("[trapfixture] input key=" + key + " keyPress method missing");
                return;
            }
            long window = windowHandle(minecraft);
            keyPress.invoke(keyboard, window, key, 0, action, 0);
        } catch (Throwable t) {
            System.out.println("[trapfixture] input key=" + key + " action=" + action + " failed: " + t);
        }
    }

    private static long windowHandle(Object minecraft) {
        try {
            Method getWindow = findMethod(minecraft.getClass(), "getWindow", "m_91268_");
            Object window = getWindow == null ? null : getWindow.invoke(minecraft);
            if (window == null) {
                return 0L;
            }
            Method handle = findMethod(window.getClass(), "getWindow", "m_85439_");
            Object value = handle == null ? null : handle.invoke(window);
            return value instanceof Number number ? number.longValue() : 0L;
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static void startMove(Object minecraft) {
        Object player = field(minecraft, "player", "f_91074_");
        moveStartX = number(call(player, "getX", "m_20185_"));
        moveStartZ = number(call(player, "getZ", "m_20189_"));
        pressKey(minecraft, GLFW_KEY_W, GLFW_PRESS);
        System.out.println("[trapfixture] input W down x=" + moveStartX + " z=" + moveStartZ);
    }

    private static void endMove(Object minecraft) {
        pressKey(minecraft, GLFW_KEY_W, GLFW_RELEASE);
        Object player = field(minecraft, "player", "f_91074_");
        double x = number(call(player, "getX", "m_20185_"));
        double z = number(call(player, "getZ", "m_20189_"));
        double dx = x - moveStartX;
        double dz = z - moveStartZ;
        System.out.println("[trapfixture] input W up dx=" + dx + " dz=" + dz
                + " moved=" + (Math.abs(dx) + Math.abs(dz) > 0.01));
    }

    private static void openInventory(Object minecraft) {
        pressKey(minecraft, GLFW_KEY_E, GLFW_PRESS);
        pressKey(minecraft, GLFW_KEY_E, GLFW_RELEASE);
        System.out.println("[trapfixture] input E press screenBefore=" + screenName(minecraft));
    }

    private static void closeInventory(Object minecraft) {
        pressKey(minecraft, GLFW_KEY_E, GLFW_PRESS);
        pressKey(minecraft, GLFW_KEY_E, GLFW_RELEASE);
    }

    // ---- true-death helpers ----

    /** Called immediately before FakeDeathScreenGuard.tick(): force the test authority. */
    public static void beforeGuard(Object minecraft) {
        if (!"e".equals(scriptMode) || !trueDeathArmed || minecraft == null) {
            return;
        }
        Object player = field(minecraft, "player", "f_91074_");
        if (player == null) {
            return;
        }
        removeClientAuthority(player);
        writeHealthData(player, 0.0F);
    }

    /** Called at Minecraft.runTick RETURN: re-assert the test-only authority value. */
    public static void afterTick(Object minecraft) {
        if (!"e".equals(scriptMode) || !trueDeathArmed || minecraft == null) {
            return;
        }
        Object player = field(minecraft, "player", "f_91074_");
        if (player == null) {
            return;
        }
        removeClientAuthority(player);
        writeHealthData(player, 0.0F);
    }

    private static volatile int authorityLogs;

    private static void removeClientAuthority(Object player) {
        try {
            ClassLoader loader = productLoader(player.getClass().getClassLoader());
            Class<?> defense = Class.forName(
                    "cn.autoforged.star_sword_mod_1785589476.hijack.PlayerDefense", true, loader);
            Field field = defense.getDeclaredField("CLIENT_REAL_HEALTH");
            field.setAccessible(true);
            Object value = field.get(null);
            if (value instanceof java.util.Map<?, ?> map) {
                Object uuid = call(player, "getUUID", "m_20148_");
                Object removed = ((java.util.Map<Object, Object>) map).remove(uuid);
                if (removed != null && authorityLogs < 3) {
                    authorityLogs++;
                    System.out.println("[trapfixture] truedeath clientAuthorityRemoved uuid=" + uuid
                            + " old=" + removed);
                }
            }
        } catch (Throwable t) {
            System.out.println("[trapfixture] truedeath removeClientAuthority failed: " + t);
        }
    }

    private static boolean writeHealthData(Object player, float health) {
        try {
            Object data = call(player, "getEntityData", "m_20088_");
            if (data == null) {
                return false;
            }
            Field itemsField = findField(data.getClass(), "itemsById", "f_135345_");
            if (itemsField == null) {
                return false;
            }
            Object itemsValue = itemsField.get(data);
            if (itemsValue == null) {
                return false;
            }
            int id = healthAccessorId(player);
            // 1.20.1 uses fastutil Int2ObjectMap, not java.util.Map; call get(int).
            Object item;
            try {
                item = itemsValue.getClass().getMethod("get", int.class).invoke(itemsValue, id);
            } catch (NoSuchMethodException notFastutil) {
                if (!(itemsValue instanceof java.util.Map<?, ?> items)) {
                    return false;
                }
                item = items.get(id);
            }
            if (item == null) {
                System.out.println("[trapfixture] truedeath health item missing id=" + id);
                return false;
            }
            Field valueField = findField(item.getClass(), "value", "f_135391_");
            if (valueField == null) {
                return false;
            }
            valueField.set(item, health);
            return true;
        } catch (Throwable t) {
            System.out.println("[trapfixture] truedeath writeHealthData failed: " + t);
            return false;
        }
    }

    private static int healthAccessorId(Object player) throws Exception {
        ClassLoader loader = player.getClass().getClassLoader();
        Class<?> living = Class.forName("net.minecraft.world.entity.LivingEntity", true, loader);
        Field field = findField(living, "DATA_HEALTH_ID", "f_20961_");
        if (field == null) {
            throw new IllegalStateException("DATA_HEALTH_ID not found");
        }
        Object accessor = field.get(null);
        Object id = call(accessor, "getId", "m_135015_");
        return id instanceof Number number ? number.intValue() : -1;
    }

    private static float rawHealth(Object player) {
        try {
            Object value = call(player, "getHealth", "m_21223_");
            return value instanceof Number number ? number.floatValue() : Float.NaN;
        } catch (Throwable t) {
            return Float.NaN;
        }
    }

    /** Creative invulnerability can survive setGameMode for a tick; clear it and hurt. */
    private static void forceHurtKill(Object serverPlayer) {
        try {
            Object abilities = call(serverPlayer, "getAbilities", "m_150110_");
            if (abilities != null) {
                for (Field field : abilities.getClass().getDeclaredFields()) {
                    if (field.getType() == boolean.class
                            && (field.getName().contains("invulnerable")
                            || "f_35975_".equals(field.getName()))) {
                        field.setAccessible(true);
                        field.setBoolean(abilities, false);
                        System.out.println("[trapfixture] truedeath abilities."
                                + field.getName() + "=false");
                    }
                }
            }
            Object sources = call(serverPlayer, "damageSources", "m_269291_");
            Object source = null;
            if (sources != null) {
                for (Method method : sources.getClass().getMethods()) {
                    if (method.getParameterCount() == 0
                            && "net.minecraft.world.damagesource.DamageSource"
                            .equals(method.getReturnType().getName())) {
                        source = method.invoke(sources);
                        System.out.println("[trapfixture] truedeath hurt source="
                                + method.getName());
                        break;
                    }
                }
            }
            Method hurt = findMethod(serverPlayer.getClass(), "hurt", "m_6469_");
            if (hurt == null || source == null) {
                System.out.println("[trapfixture] truedeath forceHurtKill unavailable hurt="
                        + (hurt != null) + " source=" + (source != null));
                return;
            }
            Object result = hurt.invoke(serverPlayer, source, Float.MAX_VALUE);
            System.out.println("[trapfixture] truedeath forceHurtKill result=" + result
                    + " healthAfter=" + call(serverPlayer, "getHealth", "m_21223_")
                    + " deadOrDying=" + call(serverPlayer, "isDeadOrDying", "m_21224_"));
        } catch (Throwable t) {
            System.out.println("[trapfixture] truedeath forceHurtKill failed: " + t);
        }
    }

    private static void prepareServerDeath(Object minecraft) {
        try {
            Object server = call(minecraft, "getSingleplayerServer", "m_91092_");
            Object playerList = server == null ? null : call(server, "getPlayerList", "m_6846_");
            Object playersValue = playerList == null ? null : call(playerList, "getPlayers", "m_11314_");
            Object clientPlayer = field(minecraft, "player", "f_91074_");
            Object uuid = call(clientPlayer, "getUUID", "m_20148_");
            if (!(playersValue instanceof java.util.List<?> players)) {
                return;
            }
            for (Object serverPlayer : players) {
                if (uuid != null && !uuid.equals(call(serverPlayer, "getUUID", "m_20148_"))) {
                    continue;
                }
                clearSwordProtection(serverPlayer);
                ClassLoader loader = productLoader(serverPlayer.getClass().getClassLoader());
                Class<?> gameType = Class.forName("net.minecraft.world.level.GameType", true, loader);
                Object survival = gameType.getField("SURVIVAL").get(null);
                Method setMode = findMethod(serverPlayer.getClass(), "setGameMode", "m_143403_");
                if (setMode != null) {
                    setMode.invoke(serverPlayer, survival);
                    System.out.println("[trapfixture] truedeath prepared survival protected="
                            + protectedState(serverPlayer));
                }
                return;
            }
        } catch (Throwable t) {
            System.out.println("[trapfixture] truedeath prepareServerDeath failed: " + t);
        }
    }

    private static void clearSwordProtection(Object serverPlayer) {
        try {
            ClassLoader loader = productLoader(serverPlayer.getClass().getClassLoader());
            Class<?> guard = Class.forName(
                    "cn.autoforged.star_sword_mod_1785589476.helper.SwordGuard", true, loader);
            Object uuid = call(serverPlayer, "getUUID", "m_20148_");
            for (Field field : guard.getDeclaredFields()) {
                if (!java.util.Map.class.isAssignableFrom(field.getType())) {
                    continue;
                }
                field.setAccessible(true);
                Object value = field.get(null);
                if (value instanceof java.util.Map<?, ?> map) {
                    ((java.util.Map<Object, Object>) map).remove(uuid);
                    System.out.println("[trapfixture] truedeath swordGuard state cleared field="
                            + field.getName() + " uuid=" + uuid);
                }
            }
        } catch (Throwable t) {
            System.out.println("[trapfixture] truedeath clearSwordProtection failed: " + t);
        }
    }

    private static String protectedState(Object serverPlayer) {
        try {
            ClassLoader loader = productLoader(serverPlayer.getClass().getClassLoader());
            Class<?> guard = Class.forName(
                    "cn.autoforged.star_sword_mod_1785589476.helper.SwordGuard", true, loader);
            for (Method method : guard.getMethods()) {
                if (method.getName().equals("isProtected") && method.getParameterCount() == 1
                        && method.getParameterTypes()[0].isInstance(serverPlayer)) {
                    method.setAccessible(true);
                    return String.valueOf(method.invoke(null, serverPlayer));
                }
            }
        } catch (Throwable t) {
            return "ERROR:" + t.getClass().getSimpleName();
        }
        return "unknown";
    }

    private static boolean clearServerInventory(Object minecraft) {
        try {
            Object server = call(minecraft, "getSingleplayerServer", "m_91092_");
            if (server == null) {
                return false;
            }
            Object playerList = call(server, "getPlayerList", "m_6846_");
            Object playersValue = call(playerList, "getPlayers", "m_11314_");
            Object clientPlayer = field(minecraft, "player", "f_91074_");
            Object uuid = call(clientPlayer, "getUUID", "m_20148_");
            if (!(playersValue instanceof java.util.List<?> players)) {
                return false;
            }
            for (Object serverPlayer : players) {
                if (uuid != null && !uuid.equals(call(serverPlayer, "getUUID", "m_20148_"))) {
                    continue;
                }
                Object inventory = call(serverPlayer, "getInventory", "m_150109_");
                if (inventory != null) {
                    try {
                        inventory.getClass().getMethod("clearContent").invoke(inventory);
                    } catch (NoSuchMethodException oldName) {
                        inventory.getClass().getMethod("m_6211_").invoke(inventory);
                    }
                }
                System.out.println("[trapfixture] truedeath server inventory cleared");
                return true;
            }
        } catch (Throwable t) {
            System.out.println("[trapfixture] truedeath clear inventory failed: " + t);
        }
        return false;
    }

    /**
     * True death without /kill permissions: clear the server player's inventory
     * (so no held sword = no L1 protection) and call {@code Entity.kill()} on the
     * integrated-server player. That is the authoritative death path; the client
     * receives the normal combat-kill packet and shows a real DeathScreen.
     */
    private static boolean killServerPlayer(Object minecraft) {
        try {
            Object server = call(minecraft, "getSingleplayerServer", "m_91092_");
            if (server == null) {
                System.out.println("[trapfixture] truedeath no integrated server");
                return false;
            }
            Object playerList = call(server, "getPlayerList", "m_6846_");
            Object playersValue = call(playerList, "getPlayers", "m_11314_");
            Object clientPlayer = field(minecraft, "player", "f_91074_");
            Object uuid = call(clientPlayer, "getUUID", "m_20148_");
            if (!(playersValue instanceof java.util.List<?> players)) {
                return false;
            }
            for (Object serverPlayer : players) {
                Object serverUuid = call(serverPlayer, "getUUID", "m_20148_");
                if (uuid != null && !uuid.equals(serverUuid)) {
                    continue;
                }
                Object inventory = call(serverPlayer, "getInventory", "m_150109_");
                if (inventory != null) {
                    try {
                        inventory.getClass().getMethod("clearContent").invoke(inventory);
                    } catch (NoSuchMethodException oldName) {
                        inventory.getClass().getMethod("m_6211_").invoke(inventory);
                    }
                }
                System.out.println("[trapfixture] truedeath serverPlayer=" + serverPlayer
                        + " inventoryCleared=true healthBefore="
                        + call(serverPlayer, "getHealth", "m_21223_")
                        + " protected=" + protectedState(serverPlayer) + " -> kill");
                // The test world kept a sword in a slot clearContent() does not
                // touch (or the grace state survived); drop the authoritative
                // SwordGuard state so kill() is not vetoed as a protected player.
                clearSwordProtection(serverPlayer);
                System.out.println("[trapfixture] truedeath protectedAfterClear="
                        + protectedState(serverPlayer));
                // Creative players are invulnerable to Entity.kill()'s hurt path.
                // Switch to survival on the authoritative side first.
                try {
                    ClassLoader loader = productLoader(serverPlayer.getClass().getClassLoader());
                    Class<?> gameType = Class.forName("net.minecraft.world.level.GameType", true, loader);
                    Object survival = gameType.getField("SURVIVAL").get(null);
                    Method setMode = findMethod(serverPlayer.getClass(), "setGameMode", "m_143403_");
                    if (setMode != null) {
                        setMode.invoke(serverPlayer, survival);
                        System.out.println("[trapfixture] truedeath gameMode=SURVIVAL");
                    }
                } catch (Throwable modeFailed) {
                    System.out.println("[trapfixture] truedeath setGameMode failed: " + modeFailed);
                }
                try {
                    Method kill = findMethod(serverPlayer.getClass(), "kill", "m_6074_");
                    if (kill == null) {
                        System.out.println("[trapfixture] truedeath kill method missing");
                        return false;
                    }
                    kill.invoke(serverPlayer);
                } catch (Throwable killFailed) {
                    System.out.println("[trapfixture] truedeath kill threw: " + killFailed);
                    return false;
                }
                float healthAfter = ((Number) call(serverPlayer, "getHealth", "m_21223_")).floatValue();
                System.out.println("[trapfixture] truedeath server kill returned healthAfter="
                        + healthAfter
                        + " deadOrDying=" + call(serverPlayer, "isDeadOrDying", "m_21224_"));
                if (healthAfter > 0.0F) {
                    forceHurtKill(serverPlayer);
                }
                return true;
            }
            System.out.println("[trapfixture] truedeath server player not found uuid=" + uuid);
        } catch (Throwable t) {
            System.out.println("[trapfixture] truedeath server kill failed: " + t);
        }
        return false;
    }

    private static void sendCommand(Object minecraft, String command) {
        try {
            Object connection = call(minecraft, "getConnection", "m_91403_");
            if (connection == null) {
                System.out.println("[trapfixture] command skipped (no connection): " + command);
                return;
            }
            Method send = findMethod(connection.getClass(), "sendCommand", "m_246623_");
            if (send == null) {
                System.out.println("[trapfixture] command method missing: " + command);
                return;
            }
            send.invoke(connection, command);
            System.out.println("[trapfixture] command sent: " + command);
        } catch (Throwable t) {
            System.out.println("[trapfixture] command failed: " + command + " " + t);
        }
    }

    private static String screenName(Object minecraft) {
        Object screen = currentScreen(minecraft);
        return screen == null ? "null" : screen.getClass().getName();
    }

    private static double number(Object value) {
        return value instanceof Number number ? number.doubleValue() : 0.0D;
    }

    private static Object field(Object target, String... names) {
        if (target == null) {
            return null;
        }
        try {
            Field found = findField(target.getClass(), names);
            return found == null ? null : found.get(target);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object call(Object target, String... names) {
        if (target == null) {
            return null;
        }
        for (String name : names) {
            try {
                Method method = target.getClass().getMethod(name);
                method.setAccessible(true);
                return method.invoke(target);
            } catch (Throwable ignored) {
                // try next name
            }
        }
        return null;
    }

    private static Method findMethod(Class<?> type, String... names) {
        for (String name : names) {
            for (Method method : type.getMethods()) {
                if (method.getName().equals(name)) {
                    method.setAccessible(true);
                    return method;
                }
            }
        }
        return null;
    }

    // ===================== generic reflection =====================

    private static Object literal(Class<?> component, String text) throws Exception {
        try {
            return component.getMethod("literal", String.class).invoke(null, text);
        } catch (NoSuchMethodException ignored) {
            return component.getMethod("m_237113_", String.class).invoke(null, text);
        }
    }

    private static Method findNoArgMethod(Class<?> type, String... names) {
        for (String name : names) {
            try {
                Method method = type.getMethod(name);
                method.setAccessible(true);
                return method;
            } catch (Throwable ignored) {
                // try next
            }
        }
        return null;
    }

    private static void setScreenField(Object minecraft, Object page) {
        try {
            Field field = findField(minecraft.getClass(), "screen", "f_91080_");
            if (field == null) {
                diag("screen field not found on " + minecraft.getClass().getName());
                return;
            }
            Object old = field.get(minecraft);
            if (old == page) {
                return;
            }
            field.set(minecraft, page);
            if (Boolean.getBoolean("trapfixture.debugscreen")) {
                Object read = field.get(minecraft);
                Object instance = null;
                try {
                    Class<?> mc = Class.forName("net.minecraft.client.Minecraft", false,
                            minecraft.getClass().getClassLoader());
                    instance = mc.getMethod("getInstance").invoke(null);
                } catch (Throwable ignored) {
                    // diagnostics only
                }
                System.out.println("[trapfixture] screen set old="
                        + (old == null ? "null" : old.getClass().getName())
                        + " new=" + page.getClass().getName()
                        + " readback=" + (read == null ? "null" : read.getClass().getName())
                        + " sameAsInstance=" + (instance == minecraft)
                        + " pageIsDeath=" + isDeathScreen(page)
                        + " guardAuthority=" + guardAuthority(minecraft)
                        + " guardSaysFake=" + guardSaysFake(minecraft));
            }
            if (old != null) {
                try {
                    Method removed = old.getClass().getMethod("removed");
                    removed.setAccessible(true);
                    removed.invoke(old);
                } catch (Throwable ignored) {
                    // old screen removed failure must not break pinning
                }
            }
        } catch (Throwable t) {
            diag("setScreenField failed: " + t);
            t.printStackTrace();
            // fail-open: the fixture must never crash the client
        }
    }

    private static boolean isDeathScreen(Object page) {
        try {
            Class<?> death = Class.forName("net.minecraft.client.gui.screens.DeathScreen", false,
                    page.getClass().getClassLoader());
            return death.isInstance(page);
        } catch (Throwable t) {
            return false;
        }
    }

    /** Diagnostic only: read the mod's own FakeDeathScreenGuard.authorityHealth(player). */
    private static String guardAuthority(Object minecraft) {
        try {
            Field pf = findField(minecraft.getClass(), "player", "f_91074_");
            Object player = pf == null ? null : pf.get(minecraft);
            if (player == null) {
                return "no-player";
            }
            ClassLoader loader = minecraft.getClass().getClassLoader();
            Class<?> guard = Class.forName(
                    "cn.autoforged.star_sword_mod_1785589476.client.FakeDeathScreenGuard", true, loader);
            Method m = guard.getMethod("authorityHealth", player.getClass());
            Object value = m.invoke(null, player);
            return String.valueOf(value);
        } catch (Throwable t) {
            return "ERROR:" + t.getClass().getSimpleName();
        }
    }

    /** Diagnostic only: ask the mod's own policy whether the current screen counts as fake. */
    private static String guardSaysFake(Object minecraft) {
        try {
            ClassLoader loader = minecraft.getClass().getClassLoader();
            Object screen = currentScreen(minecraft);
            boolean isDeath = screen != null && isDeathScreen(screen);
            Class<?> policy = Class.forName(
                    "cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapPolicy", true, loader);
            Method m = policy.getMethod("isFakeDeathScreen", boolean.class, float.class);
            String authority = guardAuthority(minecraft);
            float hp;
            try {
                hp = Float.parseFloat(authority);
            } catch (Throwable t) {
                hp = Float.NaN;
            }
            return String.valueOf(m.invoke(null, isDeath, hp));
        } catch (Throwable t) {
            return "ERROR:" + t.getClass().getSimpleName();
        }
    }

    private static Field findField(Class<?> type, String... names) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (String name : names) {
                try {
                    Field field = c.getDeclaredField(name);
                    field.setAccessible(true);
                    return field;
                } catch (Throwable ignored) {
                    // try next name / superclass
                }
            }
        }
        return null;
    }
}
