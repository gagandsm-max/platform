package com.platform.core.domain.recurring;

import com.sun.source.tree.*;
import com.sun.source.util.*;
import org.junit.jupiter.api.Test;
import javax.tools.*;
import java.net.URI;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Parsed Java invocation and method-reference inventory, including classified non-recurring homonyms. */
class RecurringMutationCallGraphTest {
    static final Set<String> MUTATORS=Set.of("replaceAssignments","insertAssignment","deleteAllAssignments","deleteAssignment");
    static Map<String,Integer> expected(){return Map.of(
        "api/RecurringScheduleController.java:replaceAssignments",1,
        "domain/onboarding/ProvisioningAssignmentInstaller.java:replaceAssignments",1,
        "domain/recurring/SensorRecurringAssignmentService.java:deleteAllAssignments",1,
        "domain/recurring/SensorRecurringAssignmentService.java:insertAssignment",1,
        "domain/recurring/SensorRecurringAssignmentService.java:deleteAssignment",1,
        "agentcontrol/AgentControlService.java:insertAssignment",2,
        "domain/capabilitypack/SensorCapabilityPackAssignmentService.java:deleteAssignment",1,
        "persistence/SensorRecurringAssignmentRepository.java:SQL_DELETE",2,
        "persistence/SensorRecurringAssignmentRepository.java:SQL_INSERT",1);}
    static Map<String,Integer> inventory(String extra) throws Exception {
        var compiler=ToolProvider.getSystemJavaCompiler();assertNotNull(compiler,"JDK parser required, not JRE");
        try(var manager=compiler.getStandardFileManager(null,null,null)){
            List<JavaFileObject> units=new ArrayList<>();
            for(String variant:List.of("main","engineering","release")){
                Path root=Path.of("src",variant,"java");if(!Files.exists(root))continue;
                try(var paths=Files.walk(root)){for(Path p:paths.filter(f->f.toString().endsWith(".java")).toList())manager.getJavaFileObjects(p).forEach(units::add);}
            }
            if(extra!=null)units.add(new SimpleJavaFileObject(URI.create("string:///Unclassified.java"),JavaFileObject.Kind.SOURCE){@Override public CharSequence getCharContent(boolean ignore){return extra;}});
            var task=(JavacTask)compiler.getTask(null,manager,null,List.of("-proc:none"),null,units);
            var result=new TreeMap<String,Integer>();
            for(var unit:task.parse()){
                String name=unit.getSourceFile().getName();int prefix=name.indexOf("com/platform/core/");String path=prefix<0?name:name.substring(prefix+18);
                new TreeScanner<Void,Void>(){
                    void add(String token){result.merge(path+":"+token,1,Integer::sum);}
                    @Override public Void visitMethodInvocation(MethodInvocationTree tree,Void unused){String call=tree.getMethodSelect().toString();String method=call.substring(call.lastIndexOf('.')+1);if(MUTATORS.contains(method))add(method);return super.visitMethodInvocation(tree,unused);}
                    @Override public Void visitMemberReference(MemberReferenceTree tree,Void unused){if(MUTATORS.contains(tree.getName().toString()))add(tree.getName().toString());return super.visitMemberReference(tree,unused);}
                    @Override public Void visitLiteral(LiteralTree tree,Void unused){if(tree.getValue() instanceof String value){String sql=value.toUpperCase(Locale.ROOT);if(sql.contains("PLATFORM.SENSOR_RECURRING_ASSIGNMENT")){if(sql.stripLeading().startsWith("DELETE "))add("SQL_DELETE");if(sql.stripLeading().startsWith("INSERT "))add("SQL_INSERT");if(sql.stripLeading().startsWith("UPDATE "))add("SQL_UPDATE");}}return super.visitLiteral(tree,unused);}
                }.scan(unit,null);
            }
            return result;
        }
    }
    @Test void everyMutationCallerHasAnExactClassifiedCount() throws Exception {assertEquals(expected(),inventory(null));}
    @Test void anUnclassifiedReplacementCallerCannotPass() throws Exception {assertNotEquals(expected(),inventory("class Unclassified { void mutate(Object service) { service.replaceAssignments(); } }"));}
    @Test void anUnclassifiedMethodReferenceCannotPass() throws Exception {assertNotEquals(expected(),inventory("class Unclassified { Object mutate(Object service) { return service::deleteAssignment; } }"));}
    @Test void aDirectSqlWriterCannotPass() throws Exception {assertNotEquals(expected(),inventory("class Unclassified { String sql = \"DELETE FROM platform.sensor_recurring_assignment\"; }"));}
}
