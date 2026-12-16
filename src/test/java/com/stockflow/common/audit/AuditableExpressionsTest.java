package com.stockflow.common.audit;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.ParameterNameDiscoverer;
import org.springframework.core.ResolvableType;
import org.springframework.expression.ParseException;
import org.springframework.expression.spel.SpelNode;
import org.springframework.expression.spel.ast.CompoundExpression;
import org.springframework.expression.spel.ast.MethodReference;
import org.springframework.expression.spel.ast.PropertyOrFieldReference;
import org.springframework.expression.spel.ast.VariableReference;
import org.springframework.expression.spel.standard.SpelExpression;
import org.springframework.expression.spel.standard.SpelExpressionParser;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every {@link Auditable} expression in the application names something its method really has.
 *
 * <p>{@link AuditAspect} never lets a bad expression fail the business operation: it logs a WARN and writes the entry
 * without its resource id or its details. That is right at run time and it is also why such a mistake survives - the
 * endpoint answers 200, every test of it passes, and the audit row silently says less than it was meant to. The one
 * that prompted this test: {@code ShipmentController.recordOutcome} still read {@code #request.outcome()} after the
 * request record lost that component, so every delivery outcome entered on behalf was audited without details.</p>
 *
 * <p>The check is static, over the compiled classes, so it needs no context and no request: each expression is parsed,
 * every {@code #variable} must be a parameter of the method (or {@code #result}), and each step of a chain that starts
 * at a variable - {@code #request.result()}, {@code #result?.data()?.id()} - must be a public method or property of
 * the type the step before it declares. Where a type cannot be told statically (an unresolved generic, {@code Object},
 * a map, a projection) the rest of that chain is left alone: the test refuses what is certainly wrong and nothing
 * else.</p>
 */
class AuditableExpressionsTest {

    private static final JavaClasses CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.stockflow");
    private static final SpelExpressionParser PARSER = new SpelExpressionParser();
    /** The discoverer {@link AuditAspect} names the arguments with. */
    private static final ParameterNameDiscoverer PARAMETER_NAMES = new DefaultParameterNameDiscoverer();

    @Test
    void everyAuditExpressionNamesWhatItsMethodHas() {
        List<String> wrong = new ArrayList<>();
        int checked = 0;
        for (JavaClass type : CLASSES) {
            for (JavaMethod declared : type.getMethods()) {
                if (!declared.isAnnotatedWith(Auditable.class)) {
                    continue;
                }
                Method method = declared.reflect();
                Auditable auditable = method.getAnnotation(Auditable.class);
                for (String expression : List.of(auditable.resourceId(), auditable.details())) {
                    if (expression.isBlank()) {
                        continue;
                    }
                    checked++;
                    for (String problem : problemsOf(method, expression)) {
                        wrong.add(method.getDeclaringClass().getSimpleName() + "." + method.getName() + ": '"
                                + expression + "' - " + problem);
                    }
                }
            }
        }
        assertThat(checked).as("@Auditable methods were found at all").isPositive();
        assertThat(wrong).as("@Auditable expressions that AuditAspect could not evaluate (it would log a WARN and "
                + "write the entry without them)").isEmpty();
    }

    @Test
    void aMethodTheArgumentDoesNotHaveIsCaught() throws NoSuchMethodException {
        Method method = Sample.class.getMethod("record", Sample.Request.class, String.class);

        assertThat(problemsOf(method, "{result: #request.result(), by: #note}")).isEmpty();
        assertThat(problemsOf(method, "#result?.id()")).isEmpty();
        assertThat(problemsOf(method, "{result: #request.result(), outcome: #request.outcome()}"))
                .singleElement().asString().contains("outcome()");
        assertThat(problemsOf(method, "#result?.code()")).singleElement().asString().contains("code()");
        assertThat(problemsOf(method, "#nope")).singleElement().asString().contains("#nope");
        assertThat(problemsOf(method, "{result: #request.result(")).singleElement().asString().contains("parse");
    }

    /** What the second test checks the checker on: a request with one component, a result with another. */
    static final class Sample {

        record Request(String result) {
        }

        record Done(String id) {
        }

        public Done record(Request request, String note) {
            return new Done(request.result() + note);
        }
    }

    private static List<String> problemsOf(Method method, String expression) {
        SpelNode root;
        try {
            root = ((SpelExpression) PARSER.parseExpression(expression)).getAST();
        } catch (ParseException unparsable) {
            return List.of("does not parse: " + unparsable.getMessage());
        }
        Map<String, ResolvableType> variables = new HashMap<>();
        String[] names = PARAMETER_NAMES.getParameterNames(method);
        for (int i = 0; i < method.getParameterCount(); i++) {
            ResolvableType type = ResolvableType.forMethodParameter(method, i);
            // MethodBasedEvaluationContext names each argument three ways.
            variables.put("a" + i, type);
            variables.put("p" + i, type);
            if (names != null) {
                variables.put(names[i], type);
            }
        }
        variables.put("result", ResolvableType.forMethodReturnType(method));
        Set<String> problems = new LinkedHashSet<>();
        walk(root, variables, problems);
        return List.copyOf(problems);
    }

    private static void walk(SpelNode node, Map<String, ResolvableType> variables, Set<String> problems) {
        if (node instanceof CompoundExpression chain && chain.getChild(0) instanceof VariableReference) {
            ResolvableType type = typeOf(chain.getChild(0), variables, problems);
            for (int i = 1; i < chain.getChildCount(); i++) {
                SpelNode step = chain.getChild(i);
                if (step instanceof MethodReference call) {
                    type = type == null ? null : returnTypeOf(type, call.getName(), call.getChildCount(), problems);
                    children(call, variables, problems);
                } else if (step instanceof PropertyOrFieldReference property) {
                    type = type == null ? null : propertyTypeOf(type, property.getName(), problems);
                } else {
                    // An index, a projection, a selection: its element type is not followed.
                    type = null;
                    walk(step, variables, problems);
                }
            }
            return;
        }
        if (node instanceof VariableReference) {
            typeOf(node, variables, problems);
            return;
        }
        children(node, variables, problems);
    }

    private static void children(SpelNode node, Map<String, ResolvableType> variables, Set<String> problems) {
        for (int i = 0; i < node.getChildCount(); i++) {
            walk(node.getChild(i), variables, problems);
        }
    }

    /** The declared type of {@code #name}; null for {@code #root} and {@code #this}, and for a name nothing declares. */
    private static ResolvableType typeOf(SpelNode variable, Map<String, ResolvableType> variables,
                                         Set<String> problems) {
        String name = variable.toStringAST().substring(1);
        if (name.equals("root") || name.equals("this")) {
            return null;
        }
        if (!variables.containsKey(name)) {
            problems.add("#" + name + " is neither a parameter of the method nor #result");
            return null;
        }
        return variables.get(name);
    }

    /** What {@code type.name(...)} returns; null when it cannot be told, a problem when {@code type} has no such method. */
    private static ResolvableType returnTypeOf(ResolvableType type, String name, int arguments, Set<String> problems) {
        Class<?> raw = known(type);
        if (raw == null) {
            return null;
        }
        List<Method> named = publicMethods(raw).stream().filter(m -> m.getName().equals(name)).toList();
        List<Method> matching = named.stream()
                .filter(m -> m.getParameterCount() == arguments || m.isVarArgs()).toList();
        if (matching.isEmpty()) {
            problems.add(raw.getSimpleName() + " has no public method " + name + "() taking " + arguments
                    + " argument(s)");
            return null;
        }
        return matching.size() == 1 ? resolved(matching.get(0).getGenericReturnType(), matching.get(0), type) : null;
    }

    /** What {@code type.name} reads: a getter, a record component or a public field. */
    private static ResolvableType propertyTypeOf(ResolvableType type, String name, Set<String> problems) {
        Class<?> raw = known(type);
        if (raw == null) {
            return null;
        }
        String capitalised = Character.toUpperCase(name.charAt(0)) + name.substring(1);
        for (Method method : publicMethods(raw)) {
            if (method.getParameterCount() == 0 && (method.getName().equals("get" + capitalised)
                    || method.getName().equals("is" + capitalised) || method.getName().equals(name))) {
                return resolved(method.getGenericReturnType(), method, type);
            }
        }
        for (Field field : raw.getFields()) {
            if (field.getName().equals(name)) {
                return ResolvableType.forField(field, type.as(field.getDeclaringClass()).resolve(raw));
            }
        }
        problems.add(raw.getSimpleName() + " has no public property " + name);
        return null;
    }

    private static ResolvableType resolved(Type returned, Method method, ResolvableType owner) {
        return ResolvableType.forType(returned, owner.as(method.getDeclaringClass()));
    }

    /** The class to look a member up on, or null where a look-up would prove nothing. */
    private static Class<?> known(ResolvableType type) {
        Class<?> raw = type.resolve();
        if (raw == null || raw == Object.class || Map.class.isAssignableFrom(raw) || raw.isArray()) {
            return null;
        }
        return raw.isPrimitive() ? null : raw;
    }

    /** Every public method SpEL may call on {@code raw}; an interface answers {@code Object}'s too. */
    private static List<Method> publicMethods(Class<?> raw) {
        List<Method> methods = new ArrayList<>(Arrays.asList(raw.getMethods()));
        if (raw.isInterface()) {
            methods.addAll(Arrays.asList(Object.class.getMethods()));
        }
        methods.removeIf(m -> !Modifier.isPublic(m.getModifiers()));
        return methods;
    }
}
