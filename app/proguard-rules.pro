# kotlinx.serialization y OkHttp incluyen sus propias reglas de R8.

# Glance apunta en el teléfono el nombre de la clase del widget: si cambiara de una versión a otra,
# los widgets ya puestos dejarían de encontrarse hasta que Android los refrescara.
-keepnames class * extends androidx.glance.appwidget.GlanceAppWidget

# Glance crea por su nombre la acción de un botón del widget; su regla guarda la clase, no el constructor.
-keepclassmembers class * implements androidx.glance.appwidget.action.ActionCallback {
    <init>();
}
