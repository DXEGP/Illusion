execute if score #step terrain_step matches 0 run fill 510 117 510 513 123 513 stone
execute if score #step terrain_step matches 10 run fill 510 117 510 513 123 513 air
scoreboard players add #step terrain_step 1
execute if score #step terrain_step matches 20 run scoreboard players set #step terrain_step 0
schedule function terrain:edit 1t replace
