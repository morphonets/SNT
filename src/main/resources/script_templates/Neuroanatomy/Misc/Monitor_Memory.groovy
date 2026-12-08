"""
file:       Monitor_Memory.groovy
keywords:   RAM, heap, garbage collection, gc, performance
info:       Runs IJ's built in Memory Monitor. Double click for gc
"""
new ij.plugin.frame.MemoryMonitor()
return null // suppress 'ignoring unsupported output' warning