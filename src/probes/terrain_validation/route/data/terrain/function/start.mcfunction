gamemode spectator @a
execute in minecraft:overworld run tp @a 256.5 130 256.5 -90 22
scoreboard objectives add terrain_step dummy
schedule function terrain:flight 200t replace
