# kotlinx.serialization y OkHttp incluyen sus propias reglas de R8.

# Glance apunta en el teléfono el nombre de la clase del widget: si cambiara de una versión a otra,
# los widgets ya puestos dejarían de encontrarse hasta que Android los refrescara.
-keepnames class * extends androidx.glance.appwidget.GlanceAppWidget
