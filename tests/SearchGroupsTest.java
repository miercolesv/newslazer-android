package org.newslazer.mobile;

import java.util.*;
import java.io.IOException;

public final class SearchGroupsTest {
    public static void main(String[] args) throws IOException {
        List<String> defaults=SearchGroups.defaults(Collections.singleton("comp.lang.java.programmer"));
        assert !defaults.isEmpty() && !defaults.contains("comp.lang.java.programmer");
        List<String> saved=new ArrayList<>();
        for(int i=0;i<10;i++)saved.add("alt.binaries.test"+i);
        assert SearchGroups.defaults(saved).equals(saved.subList(0,8));
        assert SearchGroups.parse("Alt. Binaries. Test,alt.binaries.test").equals(Collections.singletonList("alt.binaries.test"));
        for(String bad:Arrays.asList("", "alt.,", "group\r\nOTHER",String.join(",",saved))){
            try{SearchGroups.parse(bad);throw new AssertionError("Invalid group accepted");}
            catch(IOException expected){}
        }
        System.out.println("SearchGroupsTest passed");
    }
}
