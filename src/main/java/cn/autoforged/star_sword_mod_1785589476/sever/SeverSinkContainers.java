package cn.autoforged.star_sword_mod_1785589476.sever;

import java.util.AbstractList;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * "黑洞容器"：恒空、吞掉一切写入的纯 JDK 容器实现（断根用的强化变体）。
 *
 * <p>和"同类型空容器"的区别只在<b>未来写入</b>：
 * <ul>
 *   <li>空容器：清空后对方 {@code add()} 回来 → 列表复活（磁盘重载、重生逻辑都会这样）；</li>
 *   <li>黑洞容器：{@code add()} 返回成功但不真的加，{@code contains} 恒 false、{@code iterator/size} 恒空，
 *       对方再怎么 register/reload 都加不回来。</li>
 * </ul>
 *
 * <p>本类只提供 {@code List/Set/Map} 的<b>纯 JDK</b>实现，因此只能替换
 * <b>字段声明类型是接口</b>（{@code List/Collection/Set/Map}）的静态容器；
 * 字段声明成具体类（如 {@code ProtectedArrayList}）时 {@code isInstance} 不通过，仍回退空容器。
 * 由 {@link SeverOptions.ContainerMode#BLACKHOLE} 开启（默认 {@code EMPTY}）。
 *
 * <p>读行为与"空容器"一致（{@code size()==0}、迭代为空、{@code get()} 越界）；
 * 这里只是把写方法改为吞掉，避免对方用一个返回 {@code true} 的 add 就把状态改回去。
 */
final class SeverSinkContainers {

    private SeverSinkContainers() {
    }

    static List<Object> newList() {
        return new SinkList();
    }

    static Set<Object> newSet() {
        return new SinkSet();
    }

    static Map<Object, Object> newMap() {
        return new SinkMap();
    }

    /** 恒空且吞掉所有写入的 List。 */
    static final class SinkList extends AbstractList<Object> {
        @Override
        public Object get(int index) {
            throw new IndexOutOfBoundsException("sink list is empty: " + index);
        }

        @Override
        public int size() {
            return 0;
        }

        @Override
        public Iterator<Object> iterator() {
            return Collections.emptyIterator();
        }

        // ---------------------------------------------------------- 写：吞掉

        @Override
        public boolean add(Object element) {
            return true;
        }

        @Override
        public void add(int index, Object element) {
        }

        @Override
        public boolean addAll(Collection<?> c) {
            return true;
        }

        @Override
        public boolean addAll(int index, Collection<?> c) {
            return true;
        }

        @Override
        public Object set(int index, Object element) {
            return null;
        }

        @Override
        public Object remove(int index) {
            return null;
        }

        @Override
        public boolean remove(Object o) {
            return false;
        }

        @Override
        public boolean removeAll(Collection<?> c) {
            return false;
        }

        @Override
        public boolean retainAll(Collection<?> c) {
            return false;
        }

        @Override
        public boolean removeIf(java.util.function.Predicate<? super Object> filter) {
            return false;
        }

        @Override
        public void replaceAll(java.util.function.UnaryOperator<Object> operator) {
        }

        @Override
        public void sort(java.util.Comparator<? super Object> c) {
        }

        @Override
        public void clear() {
        }
    }

    /** 恒空且吞掉所有写入的 Set。 */
    static final class SinkSet extends AbstractSet<Object> {
        @Override
        public int size() {
            return 0;
        }

        @Override
        public Iterator<Object> iterator() {
            return Collections.emptyIterator();
        }

        @Override
        public boolean contains(Object o) {
            return false;
        }

        @Override
        public boolean add(Object element) {
            return true;
        }

        @Override
        public boolean addAll(Collection<?> c) {
            return true;
        }

        @Override
        public boolean remove(Object o) {
            return false;
        }

        @Override
        public boolean removeAll(Collection<?> c) {
            return false;
        }

        @Override
        public boolean retainAll(Collection<?> c) {
            return false;
        }

        @Override
        public boolean removeIf(java.util.function.Predicate<? super Object> filter) {
            return false;
        }

        @Override
        public void clear() {
        }
    }

    /** 恒空且吞掉所有写入的 Map。 */
    static final class SinkMap extends AbstractMap<Object, Object> {
        @Override
        public int size() {
            return 0;
        }

        @Override
        public boolean isEmpty() {
            return true;
        }

        @Override
        public boolean containsKey(Object key) {
            return false;
        }

        @Override
        public boolean containsValue(Object value) {
            return false;
        }

        @Override
        public Object get(Object key) {
            return null;
        }

        @Override
        public Set<Entry<Object, Object>> entrySet() {
            return Collections.emptySet();
        }

        @Override
        public Set<Object> keySet() {
            return Collections.emptySet();
        }

        @Override
        public Collection<Object> values() {
            return Collections.emptyList();
        }

        // ---------------------------------------------------------- 写：吞掉

        @Override
        public Object put(Object key, Object value) {
            return null;
        }

        @Override
        public Object putIfAbsent(Object key, Object value) {
            return null;
        }

        @Override
        public void putAll(Map<?, ?> m) {
        }

        @Override
        public Object remove(Object key) {
            return null;
        }

        @Override
        public boolean remove(Object key, Object value) {
            return false;
        }

        @Override
        public boolean replace(Object key, Object oldValue, Object newValue) {
            return false;
        }

        @Override
        public Object replace(Object key, Object value) {
            return null;
        }

        @Override
        public void replaceAll(java.util.function.BiFunction<? super Object, ? super Object, ?> function) {
        }

        @Override
        public Object computeIfAbsent(Object key,
                                      java.util.function.Function<? super Object, ?> mappingFunction) {
            return null;
        }

        @Override
        public Object computeIfPresent(Object key,
                                       java.util.function.BiFunction<? super Object, ? super Object, ?> remappingFunction) {
            return null;
        }

        @Override
        public Object compute(Object key,
                              java.util.function.BiFunction<? super Object, ? super Object, ?> remappingFunction) {
            return null;
        }

        @Override
        public Object merge(Object key, Object value,
                            java.util.function.BiFunction<? super Object, ? super Object, ?> remappingFunction) {
            return null;
        }

        @Override
        public void clear() {
        }
    }
}
