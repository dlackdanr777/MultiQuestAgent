package tdg.oculuswirelessadb.agent;

/** In-memory evidence from StoryWing broadcasts. Never grants control or resumes capture. */
final class LessonBatterySession {
    final String name;
    final long start;
    private static volatile LessonBatterySession active;

    private LessonBatterySession(String name, long start) {
        this.name = name;
        this.start = start;
    }

    static synchronized void event(String name, String state, long now) {
        if ("active".equals(state)) {
            if (active == null || !name.equals(active.name)) {
                active = new LessonBatterySession(name, now);
            }
        } else if ("open".equals(state) || (active != null && name.equals(active.name))) {
            active = null;
        }
    }

    static synchronized void clear() { active = null; }
    static LessonBatterySession current() { return active; }
}
