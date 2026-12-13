package com.arthur.labops;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.lang.model.element.Modifier;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;

import com.sun.source.tree.ClassTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;

/**
 * 从 EquipmentRepository 的悲观锁方法反查调用链，包括服务字段和类内 helper；
 * 只检查数据库设备行锁，不把 Redis/本地预约锁或只读路由查询当成数据库行锁。
 */
class EquipmentLockIsolationSourceTest {

    @Test
    void equipmentRowLocksRequireExplicitReadCommittedOnTransactionEntry() throws Exception {
        Map<Method, Source> methods = scanSources();
        assertThat(methods.entrySet()).anyMatch(entry -> entry.getKey().owner().equals("EquipmentRepository")
                && entry.getValue().equipmentLock());

        List<Method> entries = methods.entrySet().stream()
                .filter(entry -> entry.getValue().transactional())
                .map(Map.Entry::getKey)
                .filter(method -> reachesLock(method, methods, new HashSet<>(), false))
                .toList();
        assertThat(entries).extracting(Method::toString).contains(
                "ReservationService.cancel/1", "ReservationService.complete/1",
                "PaymentCallbackService.handle/1", "EquipmentStatusService.sync/1");
        assertThat(entries).allSatisfy(entry -> assertThat(methods.get(entry).readCommitted())
                .as("%s locks an equipment row; declare READ_COMMITTED on the transaction entry", entry)
                .isTrue());

        assertThat(methods.entrySet()).filteredOn(entry ->
                        entry.getValue().publicMethod() && !entry.getValue().transactional()
                        && !entry.getValue().equipmentLock()
                        && reachesLock(entry.getKey(), methods, new HashSet<>(), true))
                .as("public entry points reaching an equipment row lock without a transaction boundary")
                .isEmpty();
    }

    private static boolean reachesLock(Method method, Map<Method, Source> methods, Set<Method> seen,
                                       boolean stopAtTransaction) {
        Source source = methods.get(method);
        if (source == null || !seen.add(method)) {
            return false;
        }
        if (source.equipmentLock()) {
            return true;
        }
        for (Method call : source.calls()) {
            Source target = methods.get(call);
            // 跨 bean 才会经过事务代理。REQUIRES_NEW 的锁由子事务持有，不约束外层。
            boolean proxied = !call.owner().equals(method.owner());
            if (target != null && proxied && (target.requiresNew()
                    || (stopAtTransaction && target.transactional()))) {
                continue;
            }
            if (reachesLock(call, methods, seen, stopAtTransaction)) {
                return true;
            }
        }
        return false;
    }

    private static Map<Method, Source> scanSources() throws Exception {
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var paths = Files.walk(Path.of("src/main/java"));
             var files = compiler.getStandardFileManager(null, null, null)) {
            var sources = paths.filter(path -> path.toString().endsWith(".java")).toList();
            var parser = (JavacTask) compiler.getTask(null, files, null, List.of("-proc:none"), null,
                    files.getJavaFileObjectsFromPaths(sources));
            Map<Method, Source> methods = new HashMap<>();
            for (var unit : parser.parse()) {
                for (Tree declaration : unit.getTypeDecls()) {
                    if (declaration instanceof ClassTree type) {
                        scanType(type, methods);
                    }
                }
            }
            return methods;
        }
    }

    private static void scanType(ClassTree type, Map<Method, Source> methods) {
        String owner = type.getSimpleName().toString();
        Map<String, String> fields = new HashMap<>();
        for (Tree member : type.getMembers()) {
            if (member instanceof VariableTree variable) {
                fields.put(variable.getName().toString(), simpleName(variable.getType().toString()));
            }
        }
        for (Tree member : type.getMembers()) {
            if (!(member instanceof MethodTree method)) {
                continue;
            }
            Set<Method> calls = new HashSet<>();
            new TreeScanner<Void, Void>() {
                @Override
                public Void visitMethodInvocation(MethodInvocationTree call, Void unused) {
                    switch (call.getMethodSelect()) {
                        case IdentifierTree local -> calls.add(
                                new Method(owner, local.getName().toString(), call.getArguments().size()));
                        case MemberSelectTree selected -> {
                            String receiver = selected.getExpression().toString();
                            String target = receiver.equals("this") ? owner : fields.get(receiver.replaceFirst("^this\\.", ""));
                            if (target != null) {
                                calls.add(new Method(target, selected.getIdentifier().toString(), call.getArguments().size()));
                            }
                        }
                        default -> { }
                    }
                    return super.visitMethodInvocation(call, unused);
                }
            }.scan(method.getBody(), null);

            Set<Modifier> flags = method.getModifiers().getFlags();
            String transaction = method.getModifiers().getAnnotations().stream()
                    .filter(annotation -> simpleName(annotation.getAnnotationType().toString()).equals("Transactional"))
                    .map(Object::toString)
                    .findFirst()
                    .orElse("");
            boolean equipmentLock = owner.equals("EquipmentRepository")
                    && method.getModifiers().getAnnotations().stream().anyMatch(annotation ->
                            simpleName(annotation.getAnnotationType().toString()).equals("Lock")
                            && annotation.toString().contains("PESSIMISTIC_"));
            methods.put(new Method(owner, method.getName().toString(), method.getParameters().size()),
                    new Source(calls, flags.contains(Modifier.PUBLIC), !transaction.isEmpty(),
                            transaction.contains("isolation = Isolation.READ_COMMITTED"),
                            transaction.contains("propagation = Propagation.REQUIRES_NEW"), equipmentLock));
        }
    }

    private static String simpleName(String type) {
        return type.substring(type.lastIndexOf('.') + 1);
    }

    private record Method(String owner, String name, int arity) {
        @Override
        public String toString() {
            return owner + "." + name + "/" + arity;
        }
    }

    private record Source(Set<Method> calls, boolean publicMethod, boolean transactional,
                          boolean readCommitted, boolean requiresNew, boolean equipmentLock) {
    }
}
