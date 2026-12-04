package veil;

import java.util.*;

/**
 * Character selection metadata; never trusts a client-selected mesh for combat,
 * ownership or hitboxes. Model bindings refer to the locally installed Characters PSX cast.
 */
public final class CharacterRoster {
    public enum Faction {
        THE_UNRAVELED("The Unraveled","Survivors whose minds endured the impossible"),
        THE_PENITENT("The Penitent","Human zealots who call madness revelation"),
        THE_BEGOTTEN("The Begotten","Monstrosities born of the breach");
        public final String display,description;
        Faction(String display,String description){this.display=display;this.description=description;}
    }
    public record Appearance(String id,Faction faction,String title,String silhouette,
                             String meshId,String sourceRequirement) {
        public boolean runtimeReady(){return meshId!=null&&!meshId.isBlank();}
    }
    private static final List<Appearance> ALL=List.of(
        new Appearance("unraveled-warden",Faction.THE_UNRAVELED,"The Watcher",
            "Police uniform and protective vest","psx-unraveled-warden","LOCAL_CHARACTERS_PSX"),
        new Appearance("unraveled-medic",Faction.THE_UNRAVELED,"The Stitcher",
            "Doctor's coat and civilian layers","psx-unraveled-medic","LOCAL_CHARACTERS_PSX"),
        new Appearance("unraveled-shade",Faction.THE_UNRAVELED,"The Hollow",
            "Dark shirt and narrow shoulders","psx-unraveled-shade","LOCAL_CHARACTERS_PSX"),
        new Appearance("unraveled-occultist",Faction.THE_UNRAVELED,"The Whisperer",
            "Long coat and ritual implements",null,"CHARACTERS_PSX_EXACT_ENTRY_PENDING"),
        new Appearance("penitent-flagellant",Faction.THE_PENITENT,"The Flagellant",
            "Masked ascetic with ragged ceremonial garb","psx-penitent-flagellant","LOCAL_CHARACTERS_PSX"),
        new Appearance("penitent-votary",Faction.THE_PENITENT,"The Votary",
            "Layered ceremonial garb","psx-penitent-votary","LOCAL_CHARACTERS_PSX"),
        new Appearance("penitent-confessor",Faction.THE_PENITENT,"The Confessor",
            "Distinctive high collar, hood and grim mask","psx-penitent-confessor","LOCAL_CHARACTERS_PSX"),
        new Appearance("begotten-harrower",Faction.THE_BEGOTTEN,"The Harrower",
            "Tall, visibly distorted inhuman silhouette","psx-begotten-harrower","LOCAL_CHARACTERS_PSX"),
        new Appearance("begotten-mourner",Faction.THE_BEGOTTEN,"The Mourner",
            "Collapsed asymmetrical form and long reaching limbs","psx-begotten-mourner","LOCAL_CHARACTERS_PSX"),
        new Appearance("begotten-devourer",Faction.THE_BEGOTTEN,"The Devourer",
            "Heavy inhuman mass, recognizable distant profile","psx-begotten-devourer","LOCAL_CHARACTERS_PSX")
    );
    private CharacterRoster(){}
    public static List<Appearance> all(){return ALL;}
    public static List<Appearance> byFaction(Faction faction){
        Objects.requireNonNull(faction);
        return ALL.stream().filter(a->a.faction()==faction).toList();
    }
    public static Appearance get(String id){
        return ALL.stream().filter(a->a.id().equals(id)).findFirst().orElse(null);
    }
}
