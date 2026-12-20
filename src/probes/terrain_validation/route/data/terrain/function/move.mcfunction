execute as @a at @s run tp @s ~4 ~ ~ -90 22
scoreboard players add #step terrain_step 1
execute if score #step terrain_step matches ..199 run schedule function terrain:move 1t replace
execute if score #step terrain_step matches 200 run schedule function terrain:prepare 1t replace
