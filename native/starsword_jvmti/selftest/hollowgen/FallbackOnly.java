/** B3 fallback 夹具：只有构造器，没有可打空方法；native 生成会失败并回退预生成字节。 */
public class FallbackOnly {

    public FallbackOnly() {
        System.out.println("FallbackOnly ctor");
    }
}
